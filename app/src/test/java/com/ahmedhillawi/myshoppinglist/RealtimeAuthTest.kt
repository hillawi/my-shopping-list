package com.ahmedhillawi.myshoppinglist

import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.realtime
import io.ktor.client.engine.okhttp.OkHttp
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Test

// Guards the pairing of the Ktor and Supabase versions in libs.versions.toml. Realtime decodes the
// login token every time the session changes, and a failure there crashes the app. JWTs are never
// base64-padded, but Ktor 3.4.0 made the helper that Supabase 3.3.0 used reject unpadded input, which
// crashed the app on reopening it for anyone whose token length wasn't a multiple of 4. Since 3.8.0
// the header and signature are decoded too, so the tokens here have to be well-formed. Needs no
// network or Supabase stack.
class RealtimeAuthTest {

    @Test
    fun `realtime accepts login tokens of any length`() = runBlocking {
        val client = createSupabaseClient(supabaseUrl = "http://localhost", supabaseKey = "test") {
            httpEngine = OkHttp.create()
            install(Realtime)
        }
        try {
            for (algorithm in listOf("HS256", "ES256", "RS256")) {
                // Growing each part one byte at a time covers every possible padding remainder.
                for (length in 0..2) {
                    val header = """{"alg":"$algorithm","kid":"${"k".repeat(length)}","typ":"JWT"}"""
                    val payload = """{"exp":4102444800,"sub":"${"x".repeat(length)}"}"""
                    val signature = ByteArray(32 + length) { it.toByte() }
                    client.realtime.setAuth(
                        listOf(header.toByteArray(), payload.toByteArray(), signature)
                            .joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
                    )
                }
            }
        } finally {
            client.close()
        }
    }
}
