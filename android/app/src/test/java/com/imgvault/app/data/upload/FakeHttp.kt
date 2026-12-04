package com.imgvault.app.data.upload

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

/**
 * Test-only HTTP: an OkHttpClient that never touches the network.
 * Every call is recorded in [captured] and answered from [handler],
 * so uploader request shapes (URL, method, form fields) are pinned
 * without a live host key — no MockWebServer in the test deps.
 */
fun fakeHttpClient(
    captured: MutableList<Request>,
    handler: (Request) -> Pair<Int, String>,
): OkHttpClient = OkHttpClient.Builder()
    .addInterceptor(Interceptor { chain ->
        val request = chain.request()
        captured.add(request)
        val (code, body) = handler(request)
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    })
    .build()

/** The request body as text (multipart parts and form fields included). */
fun Request.bodyText(): String {
    val buffer = Buffer()
    body?.writeTo(buffer)
    return buffer.readUtf8()
}
