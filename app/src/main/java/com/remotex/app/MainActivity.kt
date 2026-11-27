package com.remotex.app

import android.os.Bundle
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.media.projection.MediaProjectionManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.content.Context
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.io.InputStream
import java.io.ByteArrayOutputStream

private fun InputStream.readBounded(maxBytes: Int): ByteArray {
  val output = ByteArrayOutputStream()
  val buffer = ByteArray(8192)
  var total = 0
  while (true) {
    val count = read(buffer)
    if (count < 0) break
    output.write(buffer, 0, count)
    total += count
    if (total > maxBytes) break
  }
  return output.toByteArray()
}

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { RemoteX(this) } }
}

@Composable fun RemoteX(ctx: Context) {
  val prefs = remember { ctx.getSharedPreferences("remx", Context.MODE_PRIVATE) }
  var lang by remember { mutableStateOf(prefs.getString("lang", "ru") ?: "ru") }
  var design by remember { mutableStateOf(prefs.getString("design", "cyber") ?: "cyber") }
  var server by remember { mutableStateOf(prefs.getString("server", "http://127.0.0.1:8765") ?: "http://127.0.0.1:8765") }
  var code by remember { mutableStateOf("") }
  var room by remember { mutableStateOf("") }
  var role by remember { mutableStateOf("none") }
  var status by remember { mutableStateOf("Disconnected") }
  var deviceInfo by remember { mutableStateOf("—") }
  var screenBitmap by remember { mutableStateOf<Bitmap?>(null) }
  var incomingFileName by remember { mutableStateOf("remotex-transfer.bin") }
  var remotePhone by remember { mutableStateOf("") }
  var remoteSmsBody by remember { mutableStateOf("") }
  var pendingFile by remember { mutableStateOf<ByteArray?>(null) }
  var socket by remember { mutableStateOf<WebSocket?>(null) }
  val incomingChunks = remember { mutableListOf<ByteArray>() }
  val createFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
    if (uri != null) pendingFile?.let { bytes -> ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } }
    pendingFile = null
  }
  val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri != null && (role == "controller" || role == "agent")) {
      try {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBounded(20 * 1024 * 1024) } ?: byteArrayOf()
        if (bytes.size > 20 * 1024 * 1024) status = "File too large (max 20 MB)"
        else {
          val name = uri.lastPathSegment?.substringAfterLast('/')?.take(100) ?: "shared-file.bin"
          val ws = socket
          Thread {
            ws?.send(JSONObject().put("type", "file_offer").put("name", name).put("size", bytes.size).toString())
            var off = 0
            while (off < bytes.size) {
              while ((ws?.queueSize() ?: 0L) > 2_000_000L) Thread.sleep(20)
              val end = minOf(off + 48_000, bytes.size)
              val payload = ByteArray(end - off + 1)
              payload[0] = 0x46.toByte()
              System.arraycopy(bytes, off, payload, 1, end - off)
              ws?.send(okio.ByteString.of(*payload))
              off = end
            }
            ws?.send(JSONObject().put("type", "file_done").put("name", name).toString())
          }.start()
        }
      } catch (e: Exception) { status = "File error: ${e.message}" }
    }
  }
  val screenConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
    if (result.resultCode == Activity.RESULT_OK && result.data != null) {
      val i = Intent(ctx, ScreenCaptureService::class.java).putExtra("resultCode", result.resultCode).putExtra("data", result.data)
      if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
      status = "Screen sharing active"
    } else status = "Screen sharing not authorized"
  }
  val client = remember { OkHttpClient.Builder().pingInterval(20, java.util.concurrent.TimeUnit.SECONDS).connectTimeout(60, java.util.concurrent.TimeUnit.SECONDS).readTimeout(60, java.util.concurrent.TimeUnit.SECONDS).build() }
  val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
  LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
  val dark = design == "cyber"
  val colors = if (dark) darkColorScheme(primary=androidx.compose.ui.graphics.Color(0xFF00D9FF), background=androidx.compose.ui.graphics.Color(0xFF080D18), surface=androidx.compose.ui.graphics.Color(0xFF121C2D)) else lightColorScheme()
  fun tr(ru:String,en:String,tk:String)= when(lang){"en"->en;"tk"->tk;else->ru}
  fun base()=server.trimEnd('/')
  fun wsUrl(r:String, t:String):String = base().replace("https://","wss://").replace("http://","ws://")+"/ws/$r/$t"
  fun connect(r:String,t:String,asRole:String) {
    socket?.close(1000,"replace")
    val req=Request.Builder().url(wsUrl(r,t)).build()
    socket=client.newWebSocket(req, object:WebSocketListener(){
      override fun onOpen(webSocket:WebSocket, response:Response){ status="Connected ($asRole)"; if(asRole=="agent") { val b=ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager; val pct=b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY); webSocket.send(JSONObject().put("type","status").put("device",Build.MODEL).put("android",Build.VERSION.RELEASE).put("battery",pct).toString()) } }
      override fun onMessage(webSocket:WebSocket,bytes:okio.ByteString){
        val packet=bytes.toByteArray()
        if(packet.isEmpty()) return
        when(packet[0].toInt()) {
          0x53 -> if(asRole=="controller") { val bmp=BitmapFactory.decodeByteArray(packet,1,packet.size-1); if(bmp!=null) screenBitmap=bmp }
          0x46 -> { if(incomingChunks.sumOf { it.size } + packet.size - 1 <= 20 * 1024 * 1024) incomingChunks.add(packet.copyOfRange(1,packet.size)) }
        }
      }
      override fun onMessage(webSocket:WebSocket,text:String){ try { val j=JSONObject(text); when(j.optString("type")){
        "status" -> deviceInfo="${j.optString("device")} · Android ${j.optString("android")} · ${j.optInt("battery")}%"
        "get_status" -> { val b=ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager; val pct=b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY); webSocket.send(JSONObject().put("type","status").put("device",Build.MODEL).put("android",Build.VERSION.RELEASE).put("battery",pct).toString()) }
        "touch" -> { if(asRole=="agent") RemoteAccessibilityService.instance?.tapNormalized(j.optDouble("x").toFloat(),j.optDouble("y").toFloat()) }
        "swipe" -> { if(asRole=="agent") RemoteAccessibilityService.instance?.swipeNormalized(j.optDouble("x1").toFloat(),j.optDouble("y1").toFloat(),j.optDouble("x2").toFloat(),j.optDouble("y2").toFloat(),j.optLong("duration",400)) }
        "file_offer" -> { incomingChunks.clear(); incomingFileName=j.optString("name","remotex-transfer.bin"); status="Receiving $incomingFileName" }
        "file_done" -> { if(incomingChunks.isNotEmpty()) { pendingFile=ByteArrayOutputStream().also { o -> incomingChunks.forEach { o.write(it) } }.toByteArray(); incomingChunks.clear(); (ctx as? Activity)?.runOnUiThread { createFile.launch(incomingFileName) } } }
        "sms_compose" -> if(asRole=="agent") { val i=Intent(Intent.ACTION_SENDTO,Uri.parse("smsto:${Uri.encode(j.optString("number"))}")); i.putExtra("sms_body",j.optString("body")); (ctx as? Activity)?.runOnUiThread { ctx.startActivity(i) } }
        "dialer" -> if(asRole=="agent") { val i=Intent(Intent.ACTION_DIAL,Uri.parse("tel:${Uri.encode(j.optString("number"))}")); (ctx as? Activity)?.runOnUiThread { ctx.startActivity(i) } }
        "screen_stop" -> if(asRole=="agent") ctx.stopService(Intent(ctx,ScreenCaptureService::class.java))
        "ping" -> webSocket.send(JSONObject().put("type","pong").toString())
      } } catch (_:Exception){} }
      override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?){ status="Error: ${t.message ?: "connection failed"}"; if(asRole=="agent") ctx.stopService(Intent(ctx,ScreenCaptureService::class.java)) }
      override fun onClosed(webSocket:WebSocket,code:Int,reason:String){ status="Disconnected"; if(asRole=="agent") ctx.stopService(Intent(ctx,ScreenCaptureService::class.java)) }
    })
    room=r; role=asRole; RemoteSocketHolder.socket=socket
  }
  suspend fun post(path:String, body:JSONObject):JSONObject = withContext(Dispatchers.IO) {
    val req=Request.Builder().url(base()+path).post(body.toString().toRequestBody("application/json".toMediaType())).build()
    client.newCall(req).execute().use { res -> val raw=res.body?.string().orEmpty(); if(!res.isSuccessful) error(raw.ifBlank { "HTTP ${res.code}" }); JSONObject(raw) }
  }
  MaterialTheme(colorScheme=colors) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement=Arrangement.spacedBy(12.dp)) {
      Text("REMOTE X", style=MaterialTheme.typography.headlineLarge)
      Text(tr("Система удалённой поддержки Android","Android remote support system","Android uzakdan goldaw ulgamy"), style=MaterialTheme.typography.bodyMedium)
      Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        listOf("ru" to "Русский","en" to "English","tk" to "Türkmençe").forEach { (v,label)-> FilterChip(selected=lang==v,onClick={lang=v;prefs.edit().putString("lang",v).apply()},label={Text(label)}) }
      }
      Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) { FilterChip(selected=dark,onClick={design="cyber";prefs.edit().putString("design",design).apply()},label={Text("Cyber Dark")}); FilterChip(selected=!dark,onClick={design="light";prefs.edit().putString("design",design).apply()},label={Text("Minimal Light")}) }
      OutlinedTextField(value=server,onValueChange={server=it;prefs.edit().putString("server",it).apply()},label={Text(tr("Адрес сервера","Server URL","Serwer salgysy"))}, modifier=Modifier.fillMaxWidth())
      Text(tr("Роль устройства","Device role","Enjamyň roly"), style=MaterialTheme.typography.titleMedium)
      Card { Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(tr("AGENT — это устройство, к которому подключаются","AGENT — this device is being connected to","AGENT — şu enjama birikilýär"))
        Button(onClick={ CoroutineScope(Dispatchers.Main).launch { try { status="Creating pair code…"; val j=post("/pair/create",JSONObject().put("device",Build.MODEL)); code=j.getString("code"); val token=j.getString("token"); connect(j.getString("room"),token,"agent") } catch(e:Exception){status="Error: ${e.message}"} } }) { Text(tr("Создать код подключения","Create pairing code","Birikme koduny döret")) }
        if(code.isNotBlank()) Text("${tr("Код","Code","Kod")}: $code",style=MaterialTheme.typography.headlineMedium)
      } }
      Card { Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(tr("CONTROLLER — устройство управления","CONTROLLER — controller device","CONTROLLER — dolandyryjy enjam"))
        OutlinedTextField(value=code,onValueChange={code=it.filter(Char::isDigit).take(6)},label={Text(tr("6-значный код","6-digit code","6 belgili kod"))})
        Button(onClick={ CoroutineScope(Dispatchers.Main).launch { try { status="Joining…"; val j=post("/pair/join",JSONObject().put("code",code)); connect(j.getString("room"),j.getString("token"),"controller") } catch(e:Exception){status="Error: ${e.message}"} } }) { Text(tr("Подключиться","Connect","Birik")) }
        Button(onClick={socket?.send(JSONObject().put("type","get_status").toString())},enabled=role=="controller") { Text(tr("Запросить состояние","Request device status","Enjam ýagdaýyny sora")) }
        Text(tr("Устройство","Device","Enjam")+": $deviceInfo")
      } }
      Card { Column(Modifier.padding(14.dp), verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(tr("Удалённая поддержка", "Remote support", "Uzakdan goldaw"), style=MaterialTheme.typography.titleMedium)
        if (role == "agent") {
          Button(onClick={ openFile.launch(arrayOf("*/*")) }) { Text(tr("Отправить файл", "Send file", "Faýl iber")) }
          Button(onClick={ ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }) { Text(tr("Включить Remote Touch в настройках Android", "Enable Remote Touch in Android settings", "Android sazlamalarynda Remote Touch aç")) }
          Button(onClick={ val mgr=ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager; screenConsent.launch(mgr.createScreenCaptureIntent()) }) { Text(tr("Разрешить трансляцию экрана", "Allow screen sharing", "Ekran paýlaşmaga rugsat ber")) }
          OutlinedButton(onClick={ ctx.stopService(Intent(ctx, ScreenCaptureService::class.java)); status="Screen sharing stopped" }) { Text(tr("Остановить трансляцию", "Stop screen sharing", "Ekran paýlaşmagy bes et")) }
          OutlinedButton(onClick={ val i=Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")); i.putExtra("sms_body", ""); ctx.startActivity(i) }) { Text(tr("Открыть SMS", "Open SMS app", "SMS aç")) }
          OutlinedButton(onClick={ ctx.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:"))) }) { Text(tr("Открыть телефон", "Open dialer", "Telefon aç")) }
        } else if (role == "controller") {
          Button(onClick={ openFile.launch(arrayOf("*/*")) }) { Text(tr("Отправить файл", "Send file", "Faýl iber")) }
          Button(onClick={ socket?.send(JSONObject().put("type","touch").put("x",0.5).put("y",0.5).toString()) }) { Text(tr("Касание (пример: центр экрана)", "Tap (example: screen center)", "Degmek (mysal: ekran merkezi)")) }
          Button(onClick={ socket?.send(JSONObject().put("type","swipe").put("x1",0.5).put("y1",0.8).put("x2",0.5).put("y2",0.3).put("duration",450).toString()) }) { Text(tr("Свайп вверх", "Swipe up", "Ýokary süýşür")) }
          OutlinedTextField(value=remotePhone,onValueChange={remotePhone=it.take(30)},label={Text(tr("Номер телефона", "Phone number", "Telefon belgisi"))},modifier=Modifier.fillMaxWidth())
          OutlinedTextField(value=remoteSmsBody,onValueChange={remoteSmsBody=it.take(1000)},label={Text(tr("Текст SMS", "SMS text", "SMS teksti"))},modifier=Modifier.fillMaxWidth())
          OutlinedButton(onClick={socket?.send(JSONObject().put("type","sms_compose").put("number",remotePhone).put("body",remoteSmsBody).toString())},enabled=remotePhone.isNotBlank()) { Text(tr("Открыть SMS на Agent", "Open SMS composer on Agent", "Agent-de SMS aç")) }
          OutlinedButton(onClick={socket?.send(JSONObject().put("type","dialer").put("number",remotePhone).toString())},enabled=remotePhone.isNotBlank()) { Text(tr("Открыть набор номера на Agent", "Open dialer on Agent", "Agent-de belgini aýlamak")) }
          OutlinedButton(onClick={socket?.send(JSONObject().put("type","screen_stop").toString())}) { Text(tr("Остановить экран Agent", "Stop Agent screen sharing", "Agent ekran paýlaşygyny bes et")) }
          screenBitmap?.let { bmp ->
            Image(bitmap=bmp.asImageBitmap(), contentDescription="Remote screen — tap to send a touch",
              modifier=Modifier.fillMaxWidth().heightIn(max=420.dp).pointerInput(bmp) {
                detectTapGestures { pos ->
                  val scale=minOf(size.width.toFloat()/bmp.width,size.height.toFloat()/bmp.height)
                  val drawnW=bmp.width*scale; val drawnH=bmp.height*scale
                  val left=(size.width-drawnW)/2f; val top=(size.height-drawnH)/2f
                  val nx=((pos.x-left)/drawnW).coerceIn(0f,1f); val ny=((pos.y-top)/drawnH).coerceIn(0f,1f)
                  socket?.send(JSONObject().put("type","touch").put("x",nx).put("y",ny).toString())
                }
              }, contentScale=ContentScale.Fit)
          }
        } else Text(tr("Подключите Controller или Agent для использования функций.", "Connect as Controller or Agent to use features.", "Funksiýalary ulanmak üçin Controller ýa-da Agent hökmünde birigiň."))
      } }
      Card { Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) { Text(tr("Состояние","Connection status","Birikme ýagdaýy"),style=MaterialTheme.typography.titleMedium); Text(status); OutlinedButton(onClick={socket?.close(1000,"user disconnect");socket=null;RemoteSocketHolder.socket=null;role="none";status="Disconnected"}){Text(tr("Отключиться","Disconnect","Baglanyşygy kes"))} } }
      Text(tr("Безопасность: подключение только по одноразовому коду. Приложение не выполняет команды оболочки и не получает скрытый доступ к экрану, SMS, звонкам или файлам.","Security: pairing uses a one-time code. The app does not run shell commands or gain hidden access to screen, SMS, calls, or files.","Howpsuzlyk: bir gezeklik kod arkaly birikýär. Programma shell buýruklaryny ýerine ýetirmeýär we ekrana, SMS-e, jaňlara ýa-da faýllara gizlin girmeýär."), style=MaterialTheme.typography.bodySmall)
    }
  }
}
