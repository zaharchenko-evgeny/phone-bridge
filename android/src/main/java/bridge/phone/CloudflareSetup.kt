package bridge.phone

import android.content.Context
import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Deploys the personal gateway into the user's own Cloudflare account, from the phone.
 *
 * The user creates an API token in their own account from a prefilled template link and pastes it here.
 * The token goes only to api.cloudflare.com. The phone generates its own device token and uploads only
 * its SHA-256 as the Worker secret, so no pairing code exists and nothing passes through a third party.
 */
class CloudflareSetup(private val context: Context) {
    class Failure(message: String) : Exception(message)

    data class Gateway(val url: String, val deviceToken: String)

    private val api = "https://api.cloudflare.com/client/v4"
    private val http = OkHttpClient.Builder().followRedirects(false)
        .callTimeout(60, TimeUnit.SECONDS).build()

    private fun call(token: String, method: String, path: String, body: okhttp3.RequestBody? = null): JSONObject {
        val request = Request.Builder().url(api + path).header("Authorization", "Bearer $token").method(method, body).build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (!response.isSuccessful || json?.optBoolean("success") != true) {
                val error = json?.optJSONArray("errors")?.optJSONObject(0)
                throw Failure(error?.let { "Cloudflare: ${it.optString("message")} (${it.optInt("code")})" }
                    ?: "Cloudflare answered ${response.code}")
            }
            return json
        }
    }

    private fun json(value: JSONObject) = value.toString().toRequestBody("application/json".toMediaType())

    private fun random(bytes: Int) = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    /** Deploy a new gateway Worker and return its address and this phone's device token. */
    fun deploy(token: String, progress: (String) -> Unit): Gateway {
        require(TOKEN.matches(token)) { "This does not look like a Cloudflare API token" }
        progress("Checking your account…")
        val accounts = call(token, "GET", "/accounts?per_page=5").getJSONArray("result")
        if (accounts.length() == 0) throw Failure("The token has no account. Create it from the link again.")
        val account = accounts.getJSONObject(0).getString("id")

        progress("Preparing workers.dev…")
        val subdomain = runCatching {
            call(token, "GET", "/accounts/$account/workers/subdomain").getJSONObject("result").optString("subdomain")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: run {
            val name = "pb-" + random(5)
            call(token, "PUT", "/accounts/$account/workers/subdomain", json(JSONObject().put("subdomain", name)))
                .getJSONObject("result").getString("subdomain")
        }

        progress("Uploading the gateway…")
        val script = "phone-" + random(10)
        val device = random(32)
        val digest = MessageDigest.getInstance("SHA-256").digest(device.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val code = context.assets.open("gateway.js").use { it.readBytes() }
        val metadata = JSONObject()
            .put("main_module", "gateway.js")
            .put("compatibility_date", "2026-06-01")
            .put("bindings", JSONArray()
                .put(JSONObject().put("type", "durable_object_namespace").put("name", "PHONE").put("class_name", "Phone"))
                .put(JSONObject().put("type", "secret_text").put("name", "DEVICE_HASH").put("text", digest)))
            .put("migrations", JSONObject().put("new_tag", "v1").put("new_sqlite_classes", JSONArray().put("Phone")))
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("metadata", null, metadata.toString().toRequestBody("application/json".toMediaType()))
            .addFormDataPart("gateway.js", "gateway.js", code.toRequestBody("application/javascript+module".toMediaType()))
            .build()
        call(token, "PUT", "/accounts/$account/workers/scripts/$script", form)

        progress("Turning on the address…")
        call(token, "POST", "/accounts/$account/workers/scripts/$script/subdomain",
            json(JSONObject().put("enabled", true).put("previews_enabled", false)))
        val url = "https://$script.$subdomain.workers.dev"

        // A new workers.dev name can take a short while to resolve.
        progress("Waiting for the gateway to come online…")
        val probe = Request.Builder().url("$url/.well-known/oauth-authorization-server").build()
        for (attempt in 1..30) {
            val ok = runCatching { http.newCall(probe).execute().use { it.isSuccessful } }.getOrDefault(false)
            if (ok) return Gateway(url, device)
            Thread.sleep(2000)
        }
        throw Failure("The gateway was deployed but $url is not reachable yet. Try again in a minute.")
    }

    /** SHA-256 of the gateway bundled in this APK, to tell whether the deployed one is older. */
    fun bundled(): String = MessageDigest.getInstance("SHA-256")
        .digest(context.assets.open("gateway.js").use { it.readBytes() }).joinToString("") { "%02x".format(it) }

    /** Replace the code of an existing gateway. Keeps its device secret and stored data. */
    fun update(token: String, url: String) {
        val script = android.net.Uri.parse(url).host?.substringBefore('.')
            ?.takeIf { it.matches(Regex("phone-[a-f0-9]{20}")) } ?: throw Failure("Unknown gateway address")
        val account = call(token, "GET", "/accounts?per_page=5").getJSONArray("result").getJSONObject(0).getString("id")
        val code = context.assets.open("gateway.js").use { it.readBytes() }
        val metadata = JSONObject()
            .put("main_module", "gateway.js")
            .put("compatibility_date", "2026-06-01")
            .put("bindings", JSONArray()
                .put(JSONObject().put("type", "durable_object_namespace").put("name", "PHONE").put("class_name", "Phone")))
            .put("keep_bindings", JSONArray().put("secret_text"))
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("metadata", null, metadata.toString().toRequestBody("application/json".toMediaType()))
            .addFormDataPart("gateway.js", "gateway.js", code.toRequestBody("application/javascript+module".toMediaType()))
            .build()
        call(token, "PUT", "/accounts/$account/workers/scripts/$script", form)
    }

    companion object {
        /** Cloudflare token formats change (older 40-character tokens, newer prefixed ones), so accept any plain token text. */
        val TOKEN = Regex("[A-Za-z0-9_.~+/=-]{30,400}")

        /** A prefilled form in the user's own account: Workers Scripts Edit and Account Settings Read only. */
        val TEMPLATE: Uri = Uri.parse("https://dash.cloudflare.com/?to=/:account/api-tokens").buildUpon()
            .appendQueryParameter("permissionGroupKeys",
                """[{"key":"workers_scripts","type":"edit"},{"key":"account_settings","type":"read"}]""")
            .appendQueryParameter("name", "Phone Bridge")
            .build()

        val SIGN_UP: Uri = Uri.parse("https://dash.cloudflare.com/sign-up")
    }
}
