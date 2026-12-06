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
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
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
import kotlinx.coroutines.delay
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
private const val ENDPOINT = "https://$HOST/try-on-file"
private val client = OkHttpClient.Builder().callTimeout(120, TimeUnit.SECONDS).build()

private val Violet = Color(0xFF8B5CF6)
private val Pink = Color(0xFFEC4899)
private val Accent = Brush.horizontalGradient(listOf(Violet, Pink))

private val IDEAS = listOf(
    "Кожаная куртка" to "a black leather jacket and blue jeans",
    "Летнее платье" to "a white summer dress",
    "Худи" to "a red hoodie and grey sweatpants",
    "Костюм" to "a navy business suit with a white shirt",
    "Плащ" to "a beige trench coat and black trousers"
)

class Picked(val bytes: ByteArray, val preview: ImageBitmap)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Violet)) {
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
            val req = Request.Builder().url(ENDPOINT)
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
    val scroll = rememberScrollState()
    val prefs = remember { ctx.getSharedPreferences("tryon", Context.MODE_PRIVATE) }
    var key by remember { mutableStateOf(prefs.getString("key", "") ?: "") }
    var keyInput by remember { mutableStateOf(key) }
    var editKey by remember { mutableStateOf(key.isBlank()) }
    var person by remember { mutableStateOf<Picked?>(null) }
    var cloth by remember { mutableStateOf<Picked?>(null) }
    var useText by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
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
    val canRun = !busy && key.isNotBlank() && person != null &&
        (if (useText) prompt.isNotBlank() else cloth != null)

    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF140C2B), Color(0xFF0A0A12))))) {
        // мягкие цветные «блики» на фоне
        Box(
            Modifier.size(380.dp).offset(x = (-120).dp, y = (-100).dp)
                .background(Brush.radialGradient(listOf(Color(0x558B5CF6), Color.Transparent)))
        )
        Box(
            Modifier.size(340.dp).align(Alignment.BottomEnd).offset(x = 100.dp, y = 80.dp)
                .background(Brush.radialGradient(listOf(Color(0x44EC4899), Color.Transparent)))
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll)
                .statusBarsPadding().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 16.dp)
                .animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Try On ✨", fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    Text("Примерка одежды по фото или описанию", fontSize = 14.sp, color = Color.White.copy(alpha = 0.65f))
                }
                if (!editKey) TextButton(onClick = { editKey = true }) { Text("🔑 ✓") }
            }

            if (editKey) {
                GlassCard("Ключ RapidAPI", "🔑") {
                    Text(
                        "Бесплатно: rapidapi.com → «Try-On Diffusion» → Subscribe → BASIC (100 запросов в месяц).",
                        fontSize = 13.sp, color = Color.White.copy(alpha = 0.7f)
                    )
                    OutlinedTextField(
                        value = keyInput, onValueChange = { keyInput = it }, singleLine = true,
                        label = { Text("x-rapidapi-key") }, visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    GradientButton("Сохранить ключ", keyInput.isNotBlank(), false) {
                        key = keyInput.trim(); prefs.edit().putString("key", key).apply(); editKey = key.isBlank()
                    }
                }
            }

            GlassCard("Ваше фото", "1") {
                PhotoSlot("Выбрать фото\nв полный рост", person, Modifier.fillMaxWidth(0.6f).align(Alignment.CenterHorizontally)) {
                    pickPerson.launch(imageOnly)
                }
            }

            GlassCard("Одежда", "2") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !useText, onClick = { useText = false }, label = { Text("📷 По фото") })
                    FilterChip(selected = useText, onClick = { useText = true }, label = { Text("✍️ По описанию") })
                }
                if (!useText) {
                    PhotoSlot("Выбрать фото\nодежды", cloth, Modifier.fillMaxWidth(0.6f).align(Alignment.CenterHorizontally)) {
                        pickCloth.launch(imageOnly)
                    }
                } else {
                    OutlinedTextField(
                        value = prompt, onValueChange = { prompt = it },
                        label = { Text("Описание (лучше по-английски)") },
                        placeholder = { Text("a black leather jacket and blue jeans") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IDEAS.forEach { (label, value) ->
                            AssistChip(onClick = { prompt = value }, label = { Text(label) })
                        }
                    }
                }
            }

            GradientButton("Примерить", canRun, busy) {
                busy = true; errorMsg = null; saved = false
                scope.launch {
                    tryOn(key, person!!.bytes, if (useText) null else cloth?.bytes, if (useText) prompt else "").fold(
                        onSuccess = { b ->
                            resultBytes = b
                            resultImg = BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
                        },
                        onFailure = { errorMsg = it.message ?: "Нет соединения" }
                    )
                    busy = false
                    if (resultImg != null && errorMsg == null) { delay(250); scroll.animateScrollTo(scroll.maxValue) }
                }
            }
            if (busy) Text("Генерация обычно занимает 5–10 секунд…", fontSize = 13.sp, color = Color.White.copy(alpha = 0.65f))
            errorMsg?.let { Text(it, color = Color(0xFFFF8A80)) }

            resultImg?.let { img ->
                GlassCard("Результат", "✓") {
                    Image(
                        img, null,
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)),
                        contentScale = ContentScale.FillWidth
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { saved = resultBytes?.let { saveToGallery(ctx, it) } ?: false },
                            modifier = Modifier.weight(1f)
                        ) { Text(if (saved) "Сохранено ✓" else "Сохранить") }
                        OutlinedButton(
                            onClick = { resultImg = null; resultBytes = null; saved = false },
                            modifier = Modifier.weight(1f)
                        ) { Text("Убрать") }
                    }
                    if (saved) Text("Файл лежит в Pictures/TryOn", fontSize = 12.sp, color = Color.White.copy(alpha = 0.6f))
                }
            }

            Text(
                "Фото отправляются на сервер сервиса. Используйте только свои. Сервис примеряет образ целиком, результат до 768×1024.",
                fontSize = 12.sp, color = Color.White.copy(alpha = 0.45f)
            )
        }
    }
}

@Composable
fun GlassCard(title: String, step: String, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape)
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(30.dp).clip(CircleShape).background(Accent), contentAlignment = Alignment.Center) {
                Text(step, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(10.dp))
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        }
        content()
    }
}

@Composable
fun GradientButton(text: String, enabled: Boolean, loading: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        Modifier.fillMaxWidth().height(58.dp).alpha(if (enabled || loading) 1f else 0.4f)
            .clip(shape).background(Accent)
            .clickable(enabled = enabled && !loading, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (loading) CircularProgressIndicator(modifier = Modifier.size(24.dp), color = Color.White, strokeWidth = 2.5.dp)
        else Text(text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun PhotoSlot(label: String, picked: Picked?, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        modifier.aspectRatio(0.75f).clip(shape)
            .background(Color.White.copy(alpha = 0.07f))
            .border(1.dp, Color.White.copy(alpha = 0.25f), shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (picked != null) {
            Image(picked.preview, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Text(
                "Заменить", fontSize = 12.sp,
                modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp)
                    .clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            )
        } else {
            Text("＋\n$label", textAlign = TextAlign.Center, fontSize = 14.sp, color = Color.White.copy(alpha = 0.7f))
        }
    }
}
