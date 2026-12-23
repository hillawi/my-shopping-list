package com.ahmedhillawi.myshoppinglist

import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.realtime
import io.ktor.client.engine.okhttp.OkHttp
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Test

// Guards the pairing of the Ktor and Supabase versions in libs.versions.toml. Realtime decodes the
// login token with a Ktor helper every time the session changes. JWTs are never base64-padded, but
// Ktor 3.4.0 made that helper reject unpadded input, which crashed the app on reopening it for
// anyone whose token length wasn't a multiple of 4. Needs no network or Supabase stack.
class RealtimeAuthTest {

    @Test
    fun `realtime accepts login tokens of any length`() = runBlocking {
        val client = createSupabaseClient(supabaseUrl = "http://localhost", supabaseKey = "test") {
            httpEngine = OkHttp.create()
            install(Realtime)
        }
        try {
            // Growing the payload one byte at a time covers every possible padding remainder.
            for (length in 0..2) {
                val payload = """{"exp":4102444800,"sub":"${"x".repeat(length)}"}"""
                val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())
                client.realtime.setAuth("header.$encoded.signature")
            }
        } finally {
            client.close()
        }
    }
}
