package com.localcall.call.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.localcall.call.CallSnapshot
import com.localcall.call.Reply
import com.localcall.call.ServerInfo
import com.localcall.call.platform.CoveCallEngine

/**
 * Debug builds only. Calls the CoveCall engine's methods from adb, as the JS UI would, and logs
 * every answer under the tag CoveCall (the engine logs snapshots and notices there too). The app
 * must be running with the module loaded (open the app once).
 *
 * ```
 * adb shell am broadcast -n com.localcall/com.localcall.call.debug.CallDebugReceiver --es cmd <cmd> [extras]
 *   host [--es name N] | stophost | accept | reject
 *   discover | stopdiscover | join --es ip A --ei port P --es room R [--es name N] | leave | call
 *   end | mic | cam | switch | speaker --ez on true|false | state | shutdown
 *   route --es route speaker|earpiece|wired|bluetooth | pip   (setAudioRoute, enterPictureInPicture)
 *   focus --es action steal|return   (another "app" takes / returns transient audio focus)
 * ```
 */
class CallDebugReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val cmd = intent.getStringExtra("cmd").orEmpty()
    if (cmd == "focus") return focus(context, intent.getStringExtra("action").orEmpty())
    val engine = CoveCallEngine.active
    if (engine == null) {
      Log.w(TAG, "debug $cmd: no engine (open the app first)")
      return
    }
    val name = intent.getStringExtra("name").orEmpty()
    Log.i(TAG, "debug command: $cmd")
    when (cmd) {
      "host" -> engine.run(LogReply<ServerInfo>(cmd)) { startLocalServer(name, it) }
      "stophost" -> engine.run(LogReply<Unit>(cmd)) { stopLocalServer(it) }
      "accept" -> engine.run(LogReply<Unit>(cmd)) { acceptCall(it) }
      "reject" -> engine.run(LogReply<Unit>(cmd)) { rejectCall(it) }
      "discover" -> engine.run(LogReply<Unit>(cmd)) { startDiscovery(it) }
      "stopdiscover" -> engine.run(LogReply<Unit>(cmd)) { stopDiscovery(it) }
      "join" -> {
        val ip = intent.getStringExtra("ip").orEmpty()
        val port = intent.getIntExtra("port", 0)
        val room = intent.getStringExtra("room").orEmpty()
        engine.run(LogReply<Unit>(cmd)) { connectToHost(ip, port, room, name, it) }
      }
      "leave" -> engine.run(LogReply<Unit>(cmd)) { disconnectFromHost(it) }
      "call" -> engine.run(LogReply<Unit>(cmd)) { startVideoCall(it) }
      "end" -> engine.run(LogReply<Unit>(cmd)) { endCall(it) }
      "mic" -> engine.run(LogReply<Boolean>(cmd)) { toggleMicrophone(it) }
      "cam" -> engine.run(LogReply<Boolean>(cmd)) { toggleCamera(it) }
      "switch" -> engine.run(LogReply<String>(cmd)) { switchCamera(it) }
      "speaker" -> engine.run(LogReply<Unit>(cmd)) { setSpeakerOn(intent.getBooleanExtra("on", true), it) }
      "route" -> engine.run(LogReply<Unit>(cmd)) { setAudioRoute(intent.getStringExtra("route").orEmpty(), it) }
      "pip" -> engine.run(LogReply<Unit>(cmd)) { enterPictureInPicture(it) }
      "state" -> engine.run(LogReply<CallSnapshot>(cmd)) { getState(it) }
      "shutdown" -> engine.run(LogReply<Unit>(cmd)) { shutdown(it) }
      else -> Log.w(TAG, "debug: unknown cmd '$cmd'")
    }
  }

  private class LogReply<T>(private val cmd: String) : Reply<T> {
    override fun resolve(value: T) {
      Log.i(TAG, "debug $cmd resolved: ${value ?: "null"}")
    }

    override fun reject(code: String, message: String) {
      Log.i(TAG, "debug $cmd rejected: $code $message")
    }
  }

  private fun focus(context: Context, action: String) {
    if (Build.VERSION.SDK_INT < 26) return
    val am = context.getSystemService(AudioManager::class.java) ?: return
    when (action) {
      "steal" -> {
        val request =
          AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
              AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build()
            )
            .setOnAudioFocusChangeListener {}
            .build()
        stolen = request
        Log.i(TAG, "debug focus steal: ${am.requestAudioFocus(request)}")
      }
      "return" -> {
        val request = stolen ?: return
        stolen = null
        Log.i(TAG, "debug focus return: ${am.abandonAudioFocusRequest(request)}")
      }
    }
  }

  private companion object {
    const val TAG = "CoveCall"
    // The receiver instance dies after onReceive; the stolen focus must outlive it.
    var stolen: AudioFocusRequest? = null
  }
}
