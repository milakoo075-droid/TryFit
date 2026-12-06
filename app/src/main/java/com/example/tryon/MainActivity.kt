package com.example.tryon

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

private const val HOST = "try-on-diffusion.p.rapidapi.com"
private const val URL = "https://$HOST/try-on-file"
private val client = OkHttpClient.Builder().callTimeout(120, TimeUnit.SECONDS).build()

class Picked(val bytes: ByteArray, val preview: ImageBitmap)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                CompositionLocalProvider(LocalContentColor provides Color.White) { App() }
            }
        }
    }
}

/** Читает фото из галереи с учётом поворота, уменьшает до 1280 px и сжимает в JPEG. */
private fun prepare(ctx: Context, uri: Uri): Picked? = runCatching {
    val src = ImageDecoder.createSource(ctx.contentResolver, uri)
    val bmp = ImageDecoder.decodeBitmap(src) { dec, info, _ ->
        dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val w = info.size.width
        val h = info.size.height
        val longSide = maxOf(w, h)
        if (longSide > 1280) {
            val s = 1280f / longSide
            dec.setTargetSize(maxOf(1, (w * s).toInt()), maxOf(1, (h * s).toInt()))
        }
    }
    val out = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
    Picked(out.toByteArray(), bmp.asImageBitmap())
}.getOrNull()

private suspend fun tryOn(key: String, person: ByteArray, cloth: ByteArray?, prompt: String): Result<ByteArray> =
    withContext(Dispatchers.IO) {
        runCatching {
            val jpeg = "image/jpeg".toMediaType()
            val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("avatar_image", "avatar.jpg", person.toRequestBody(jpeg))
            if (cloth != null) form.addFormDataPart("clothing_image", "clothing.jpg", cloth.toRequestBody(jpeg))
            if (prompt.isNotBlank()) form.addFormDataPart("clothing_prompt", prompt.trim())
            val req = Request.Builder().url(URL)
                .header("x-rapidapi-key", key).header("x-rapidapi-host", HOST)
                .post(form.build()).build()
            client.newCall(req).execute().use { r ->
                val bytes = r.body?.bytes() ?: ByteArray(0)
                when (r.code) {
                    200 -> bytes
                    400 -> error("Запрос отклонён (400): фото не подошло или сработал фильтр. ${String(bytes).take(150)}")
                    403 -> error("Ключ не подходит (403). Проверьте ключ и подписку на тариф BASIC.")
                    429 -> error("Лимит запросов исчерпан (429). Бесплатно доступно 100 в месяц.")
                    else -> error("Ошибка сервера (${r.code}). Попробуйте позже.")
                }
            }
        }
    }

private fun saveToGallery(ctx: Context, bytes: ByteArray): Boolean = runCatching {
    val v = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "tryon_${System.currentTimeMillis()}.jpg")
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TryOn")
    }
    val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)!!
    ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
}.isSuccess

@Composable
fun App() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("tryon", Context.MODE_PRIVATE) }
    var key by remember { mutableStateOf(prefs.getString("key", "") ?: "") }
    var keyInput by remember { mutableStateOf(key) }
    var editKey by remember { mutableStateOf(key.isBlank()) }
    var person by remember { mutableStateOf<Picked?>(null) }
    var cloth by remember { mutableStateOf<Picked?>(null) }
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var resultBytes by remember { mutableStateOf<ByteArray?>(null) }
    var resultImg by remember { mutableStateOf<ImageBitmap?>(null) }
    var saved by remember { mutableStateOf(false) }

    val pickPerson = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { person = withContext(Dispatchers.IO) { prepare(ctx, uri) } }
    }
    val pickCloth = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { cloth = withContext(Dispatchers.IO) { prepare(ctx, uri) } }
    }
    val imageOnly = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
    val canRun = !busy && key.isNotBlank() && person != null && (cloth != null || prompt.isNotBlank())

    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF1B1035), Color(0xFF0B0B14))))) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .statusBarsPadding().navigationBarsPadding().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Try On", fontSize = 32.sp, fontWeight = FontWeight.Bold)
            Text("Примерка одежды по фото или описанию", color = Color.White.copy(alpha = 0.7f))

            if (editKey) {
                Text("Ключ RapidAPI (бесплатно: rapidapi.com → «Try-On Diffusion» → Subscribe → BASIC, 100 запросов в месяц)",
                    fontSize = 13.sp, color = Color.White.copy(alpha = 0.7f))
                OutlinedTextField(
                    value = keyInput, onValueChange = { keyInput = it }, singleLine = true,
                    label = { Text("x-rapidapi-key") }, visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Button(onClick = {
                    key = keyInput.trim(); prefs.edit().putString("key", key).apply(); editKey = key.isBlank()
                }, enabled = keyInput.isNotBlank()) { Text("Сохранить ключ") }
            } else {
                TextButton(onClick = { editKey = true }) { Text("Ключ сохранён ✓  Изменить") }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PhotoSlot("Ваше фото", person, Modifier.weight(1f)) { pickPerson.launch(imageOnly) }
                PhotoSlot("Фото одежды", cloth, Modifier.weight(1f)) { pickCloth.launch(imageOnly) }
            }
            OutlinedTextField(
                value = prompt, onValueChange = { prompt = it },
                label = { Text("Или опишите одежду (лучше по-английски)") },
                placeholder = { Text("a black leather jacket and blue jeans") },
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = {
                    busy = true; error = null; saved = false
                    scope.launch {
                        tryOn(key, person!!.bytes, cloth?.bytes, prompt).fold(
                            onSuccess = { b ->
                                resultBytes = b
                                resultImg = BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
                            },
                            onFailure = { error = it.message ?: "Нет соединения" }
                        )
                        busy = false
                    }
                },
                enabled = canRun,
                modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(18.dp)
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else Text("Примерить", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
            error?.let { Text(it, color = Color(0xFFFF8A80)) }

            resultImg?.let { img ->
                Image(
                    img, null,
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)),
                    contentScale = ContentScale.FillWidth
                )
                OutlinedButton(
                    onClick = { saved = resultBytes?.let { saveToGallery(ctx, it) } ?: false },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (saved) "Сохранено в Pictures/TryOn ✓" else "Сохранить в галерею") }
            }
            Text(
                "Фото отправляются на сервер сервиса. Используйте только свои. Результат примеряет образ целиком и ограничен размером 768×1024.",
                fontSize = 12.sp, color = Color.White.copy(alpha = 0.5f)
            )
        }
    }
}

@Composable
fun PhotoSlot(label: String, picked: Picked?, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        modifier.aspectRatio(0.75f).clip(shape)
            .background(Color.White.copy(alpha = 0.08f))
            .border(1.dp, Color.White.copy(alpha = 0.25f), shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (picked != null) Image(picked.preview, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text("＋\n$label", textAlign = TextAlign.Center, color = Color.White.copy(alpha = 0.7f))
    }
}
