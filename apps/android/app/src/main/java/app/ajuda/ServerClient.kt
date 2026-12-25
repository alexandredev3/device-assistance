package app.ajuda

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Talks to the server that runs the AI. Each call returns the next action to perform. */
class ServerClient(private val base: String = "http://127.0.0.1:8787") {

    class Action(val tool: String, val input: JSONObject)

    private var taskId = ""

    suspend fun start(request: String, screen: String, apps: List<String>, previous: Pair<String, String>?): Action {
        val body = JSONObject().put("request", request).put("screen", screen).put("apps", JSONArray(apps))
        previous?.let { (asked, answered) -> body.put("previous", JSONObject().put("request", asked).put("message", answered)) }
        val r = call("/tasks", body)
        taskId = r.getString("taskId")
        return action(r)
    }

    suspend fun report(text: String, image: String?): Action =
        action(call("/tasks/$taskId/result", JSONObject().put("text", text).putOpt("image", image)))

    suspend fun cancel() {
        if (taskId.isNotEmpty()) call("/tasks/$taskId/cancel", JSONObject())
    }

    suspend fun isReachable(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL("$base/health").openConnection() as HttpURLConnection
            c.connectTimeout = 2000
            c.readTimeout = 2000
            try {
                c.responseCode == 200
            } finally {
                c.disconnect()
            }
        }.getOrDefault(false)
    }

    private fun action(r: JSONObject) = r.getJSONObject("action").let { Action(it.getString("tool"), it.getJSONObject("input")) }

    /** Runs on its own thread, because closing the connection is the only way to interrupt it when the person presses PARAR. */
    private suspend fun call(path: String, body: JSONObject): JSONObject = suspendCancellableCoroutine { done ->
        val c = URL(base + path).openConnection() as HttpURLConnection
        done.invokeOnCancellation { thread { c.disconnect() } }
        thread(name = "server-call") {
            try {
                c.requestMethod = "POST"
                c.connectTimeout = 5000
                c.readTimeout = 120_000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                if (c.responseCode != 200) throw IOException("Server answered ${c.responseCode}")
                val r = JSONObject(c.inputStream.use { it.readBytes().decodeToString() })
                if (done.isActive) done.resume(r)
            } catch (e: Exception) {
                if (done.isActive) done.resumeWithException(IOException(e))
            } finally {
                c.disconnect()
            }
        }
    }
}
