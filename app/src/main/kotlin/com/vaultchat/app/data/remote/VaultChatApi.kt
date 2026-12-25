package com.vaultchat.app.data.remote

import com.vaultchat.app.data.remote.dto.EncryptedMessageEnvelopeDto
import com.vaultchat.app.data.remote.dto.PreKeyBundleDto
import com.vaultchat.app.data.remote.dto.PushTokenRequestDto
import com.vaultchat.app.data.remote.dto.ReceiptAckDto
import com.vaultchat.app.data.remote.dto.ServerAckDto
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import java.util.concurrent.TimeUnit

interface VaultChatApi {
    @POST("keys/bundle")
    suspend fun uploadPreKeyBundle(@Body bundle: PreKeyBundleDto): ServerAckDto

    @GET("keys/bundle/{userId}")
    suspend fun fetchPreKeyBundle(@Path("userId") userId: String): PreKeyBundleDto

    @POST("messages/encrypted")
    suspend fun sendEncryptedMessage(@Body envelope: EncryptedMessageEnvelopeDto): ServerAckDto

    @POST("messages/receipt")
    suspend fun sendReceipt(@Body receipt: ReceiptAckDto): ServerAckDto

    @POST("devices/push-token")
    suspend fun registerPushToken(@Body request: PushTokenRequestDto): ServerAckDto

    companion object {
        fun create(baseUrl: String, json: Json): VaultChatApi {
            val logging = HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.BASIC
            }
            val okHttp = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .addInterceptor(logging)
                .build()

            val retrofit = Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(okHttp)
                .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
                .build()

            return retrofit.create(VaultChatApi::class.java)
        }
    }
}
