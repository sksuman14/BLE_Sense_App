package com.blesense.app.api

import android.content.Context
import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.Response
import java.util.concurrent.TimeUnit

// Generic data packet to be sent to the backend
@Keep
data class SensorPacket(
    @SerializedName("timestamp")
    val timestamp: Long? = null,
    @SerializedName("data")
    val data: Map<String, Any>
)

// Dynamic tunnel response returned by /api/system/tunnel
@Keep
data class SystemTunnelResponse(
    @SerializedName("status")
    val status: String? = null,
    @SerializedName("tunnel_url")
    val tunnelUrl: String? = null,
    @SerializedName("updated_at")
    val updatedAt: String? = null
)

@Keep
interface BackendService {
    @POST("api/packets")
    suspend fun sendSensorData(@Body packet: SensorPacket): Response<Void>

    @POST("api/packets")
    suspend fun sendSensorDataBatch(
        @Body packets: List<SensorPacket>,
        @retrofit2.http.Header("X-Local-Uploaded") localUploaded: String? = null,
        @retrofit2.http.Header("X-Upload-Time") uploadTime: String? = null,
        @retrofit2.http.Header("X-API-Key") apiKey: String? = null
    ): Response<Void>

    // Cloudflare specific endpoint
    @POST("api/packets")
    suspend fun sendSensorDataCloudflare(@Body packet: SensorPacket): Response<Void>

    @POST("api/packets")
    suspend fun sendSensorDataBatchCloudflare(
        @Body packets: List<SensorPacket>,
        @retrofit2.http.Header("X-Upload-Time") uploadTime: String? = null
    ): Response<Void>

    // Dynamic tunnel discovery
    @GET("api/system/tunnel")
    suspend fun getActiveTunnel(): Response<SystemTunnelResponse>
}

object RetrofitClient {
    const val RENDER_BASE_URL = "https://ble-sense-rqnu.onrender.com/"
    const val AWS_BASE_URL = "https://pfo7aw3g62.execute-api.ap-south-1.amazonaws.com/"
    private const val PREFS_NAME = "ble_sense_tunnel_prefs"
    private const val KEY_TUNNEL_URL = "cached_tunnel_url"

    // Default fallback tunnel URL
    @Volatile
    private var activeCloudflareUrl: String = "https://yellow-lottery-passed-objectives.trycloudflare.com/"

    @Volatile
    private var _cloudflareService: BackendService? = null

    // Custom OkHttp client with extended 60-second timeouts & connection pooling
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val renderInstance: BackendService by lazy {
        Retrofit.Builder()
            .baseUrl(RENDER_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(BackendService::class.java)
    }

    val awsInstance: BackendService by lazy {
        Retrofit.Builder()
            .baseUrl(AWS_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(BackendService::class.java)
    }

    val cloudflareInstance: BackendService
        get() {
            return _cloudflareService ?: synchronized(this) {
                _cloudflareService ?: buildCloudflareService(activeCloudflareUrl).also {
                    _cloudflareService = it
                }
            }
        }

    private fun buildCloudflareService(url: String): BackendService {
        val sanitizedUrl = if (url.endsWith("/")) url else "$url/"
        return Retrofit.Builder()
            .baseUrl(sanitizedUrl)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(BackendService::class.java)
    }

    /**
     * Restores the last active Cloudflare tunnel URL from local storage.
     */
    fun initFromCache(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cached = prefs.getString(KEY_TUNNEL_URL, null)
        if (!cached.isNullOrBlank() && cached != activeCloudflareUrl) {
            synchronized(this) {
                activeCloudflareUrl = if (cached.endsWith("/")) cached else "$cached/"
                _cloudflareService = buildCloudflareService(activeCloudflareUrl)
            }
            android.util.Log.i("RetrofitClient", "Restored Cloudflare tunnel from cache: $activeCloudflareUrl")
        }
    }

    /**
     * Dynamically queries the Render backend for the current live Cloudflare tunnel URL.
     * Automatically updates the active endpoint so no re-compiling is needed when PC boots.
     */
    suspend fun syncTunnelUrl(context: Context): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                initFromCache(context)

                val response = renderInstance.getActiveTunnel()
                if (response.isSuccessful && response.body() != null) {
                    val tunnelUrl = response.body()?.tunnelUrl
                    if (!tunnelUrl.isNullOrBlank()) {
                        val sanitized = if (tunnelUrl.endsWith("/")) tunnelUrl else "$tunnelUrl/"
                        if (sanitized != activeCloudflareUrl) {
                            synchronized(this@RetrofitClient) {
                                activeCloudflareUrl = sanitized
                                _cloudflareService = buildCloudflareService(activeCloudflareUrl)
                            }
                            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putString(KEY_TUNNEL_URL, sanitized)
                                .apply()
                            android.util.Log.i("RetrofitClient", "Auto-updated Cloudflare tunnel to: $sanitized")
                        }
                        return@withContext true
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("RetrofitClient", "Tunnel sync failed (using fallback/cached): ${e.message}")
            }
            return@withContext false
        }
    }

    // For backward compatibility
    val instance: BackendService get() = renderInstance
}
