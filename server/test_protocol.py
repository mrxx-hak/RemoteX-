from fastapi.testclient import TestClient
from main import app

def test_pair_code_one_time():
    c=TestClient(app)
    a=c.post('/pair/create',json={'device':'Test'}); assert a.status_code==200
    code=a.json()['code']
    b=c.post('/pair/join',json={'code':code}); assert b.status_code==200
    assert c.post('/pair/join',json={'code':code}).status_code==409

def test_health():
    assert TestClient(app).get('/health').json()['ok'] is True

def test_controller_commands_and_binary_are_relayed():
    c = TestClient(app)
    created = c.post('/pair/create', json={'device': 'Agent'}).json()
    joined = c.post('/pair/join', json={'code': created['code']}).json()
    agent_path = f"/ws/{created['room']}/{created['token']}"
    controller_path = f"/ws/{joined['room']}/{joined['token']}"
    with c.websocket_connect(agent_path) as agent:
        with c.websocket_connect(controller_path) as controller:
            assert agent.receive_json()["type"] == "get_status"
            controller.send_json({'type': 'touch', 'x': 0.5, 'y': 0.5})
            assert agent.receive_json()['type'] == 'touch'
            controller.send_json({'type': 'sms_compose', 'number': '+490000', 'body': 'test'})
            assert agent.receive_json()['type'] == 'sms_compose'
            controller.send_bytes(b'\x46hello')
            assert agent.receive_bytes() == b'\x46hello'
