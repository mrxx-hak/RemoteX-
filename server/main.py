from fastapi import FastAPI, WebSocket, WebSocketDisconnect, HTTPException, Request
from pydantic import BaseModel
from secrets import randbelow, token_urlsafe
from time import time
from typing import Dict
import asyncio

app = FastAPI(title="REMOTE X Pairing Server", version="0.3.0")
rooms: Dict[str, dict] = {}
class Create(BaseModel): device: str = "Android"
class Join(BaseModel): code: str

@app.get("/health")
def health(): return {"ok": True, "service": "REMOTE X", "version": "0.3.0"}

@app.post("/pair/create")
def create(data: Create):
    # Codes expire after 5 minutes; only one controller may claim a room.
    for _ in range(20):
        code=f"{randbelow(1000000):06d}"
        if code not in rooms: break
    for k in [k for k,v in rooms.items() if time()-v["created"]>3600 and v["room"] not in peers]: rooms.pop(k,None)
    agent_token=token_urlsafe(32); room=token_urlsafe(18)
    rooms[code]={"room":room,"agent_token":agent_token,"controller_token":None,"created":time(),"device":data.device,"claimed":False}
    return {"code":code,"room":room,"token":agent_token,"expires_in":300}

fails: Dict[str, list] = {}

def client_ip(req: Request) -> str:
    fwd = req.headers.get("x-forwarded-for")
    return fwd.split(",")[0].strip() if fwd else (req.client.host if req.client else "?")

def check_rate(ip: str):
    # Protection against guessing 6-digit codes on a public server: 10 failures per 5 minutes per IP.
    now = time(); recent = [t for t in fails.get(ip, []) if now - t < 300]; fails[ip] = recent
    if len(recent) >= 10: raise HTTPException(429, "Too many attempts, try again later")

def fail(ip: str, code: int, msg: str):
    fails.setdefault(ip, []).append(time()); raise HTTPException(code, msg)

@app.post("/pair/join")
def join(data: Join, request: Request):
    ip = client_ip(request); check_rate(ip)
    item=rooms.get(data.code)
    if not item or time()-item["created"]>300: fail(ip, 404, "Pair code expired or not found")
    if item["claimed"]: fail(ip, 409, "Pair code already used")
    item["claimed"]=True; item["controller_token"]=token_urlsafe(32)
    return {"room":item["room"],"token":item["controller_token"]}

@app.websocket("/ws/{room}/{token}")
async def websocket(ws: WebSocket, room: str, token: str):
    found=next((v for v in rooms.values() if v["room"]==room),None)
    if not found or token not in (found["agent_token"],found["controller_token"]):
        await ws.close(code=4401); return
    role="agent" if token==found["agent_token"] else "controller"
    await ws.accept()
    peers.setdefault(room,{})[role]=ws
    try:
        if role=="controller" and "agent" in peers.get(room,{}):
            await peers[room]["agent"].send_json({"type":"get_status"})
        while True:
            packet = await ws.receive()
            if packet.get("type") == "websocket.disconnect":
                break
            if packet.get("bytes") is not None:
                payload = packet["bytes"]
                if len(payload) > 1_500_000:
                    await ws.close(code=1009); break
                if not payload or payload[0] not in (0x46, 0x53):
                    await ws.close(code=1003); break
                if payload[0] == 0x53 and role != "agent":
                    await ws.close(code=1008); break
                other_role = "controller" if role == "agent" else "agent"
                other = peers.get(room, {}).get(other_role)
                if other:
                    await other.send_bytes(payload)
                continue
            msg=packet.get("text")
            if not msg: continue
            import json
            msg=json.loads(msg); typ=msg.get("type")
            # Deliberately narrow protocol: no shell, arbitrary file access, or hidden controls.
            if role=="agent" and typ=="status":
                other=peers.get(room,{}).get("controller")
                if other:
                    try: await other.send_json(msg)
                    except: pass
            elif role=="controller" and typ=="get_status":
                other=peers.get(room,{}).get("agent")
                if other: await other.send_json({"type":"get_status"})
            elif role=="controller" and typ in ("touch", "swipe", "screen_start", "screen_stop", "sms_compose", "dialer"):
                # Explicit, narrow remote-support command allowlist. No shell or arbitrary intents.
                if typ in ("touch", "swipe"):
                    invalid = any(key in msg and (not isinstance(msg[key], (int, float)) or abs(msg[key]) > 10000)
                                  for key in ("x", "y", "x1", "y1", "x2", "y2"))
                    if invalid:
                        await ws.send_json({"type":"error", "message":"Invalid gesture coordinate"})
                        continue
                if typ == "sms_compose" and (len(str(msg.get("number", ""))) > 30 or len(str(msg.get("body", ""))) > 1000):
                    await ws.send_json({"type":"error", "message":"SMS fields too long"}); continue
                if typ == "dialer" and len(str(msg.get("number", ""))) > 30:
                    await ws.send_json({"type":"error", "message":"Phone number too long"}); continue
                other=peers.get(room,{}).get("agent")
                if other: await other.send_json(msg)
            elif typ in ("file_offer", "file_done"):
                if typ == "file_offer":
                    size = msg.get("size", 0)
                    if not isinstance(size, int) or size < 0 or size > 20 * 1024 * 1024:
                        await ws.send_json({"type":"error", "message":"File limit is 20 MB"}); continue
                other_role = "controller" if role == "agent" else "agent"
                other=peers.get(room,{}).get(other_role)
                if other: await other.send_json(msg)
            elif typ=="pong":
                pass
    except WebSocketDisconnect: pass
    finally:
        if peers.get(room,{}).get(role) is ws: peers[room].pop(role,None)
        if not peers.get(room): peers.pop(room,None)

peers: Dict[str, dict] = {}
