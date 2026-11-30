package ucb.edu.bo.vision.presentation.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Rect
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import majo.shared.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
actual fun CameraTextScanner(
    isPaused: Boolean,
    onTextRecognized: (String) -> Unit,
    modifier: Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasPermission = granted }

    LaunchedEffect(Unit) {
        if (!hasPermission) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    if (!hasPermission) {
        Column(
            modifier = modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(stringResource(Res.string.vision_permission_needed))
            Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                Text(stringResource(Res.string.vision_permission_button))
            }
        }
        return
    }

    // 2. Vista de la camara (PreviewView de CameraX dentro de Compose)
    val currentOnText by rememberUpdatedState(onTextRecognized)
    val previewView = remember {
        // FILL_CENTER: la imagen llena el cuadro y se recortan los bordes que no entran
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }

    // Pausa: se deja de analizar y se congela el ultimo cuadro (no se guarda ninguna foto)
    val pausedFlag = remember { AtomicBoolean(isPaused) }
    var frozenFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(isPaused) {
        pausedFlag.set(isPaused)
        frozenFrame = if (isPaused) previewView.bitmap?.asImageBitmap() else null
    }

    // 3. CameraX: Preview muestra la camara e ImageAnalysis pasa cada cuadro a ML Kit
    DisposableEffect(lifecycleOwner) {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val providerFuture = ProcessCameraProvider.getInstance(context)
        var cameraProvider: ProcessCameraProvider? = null
        // Si se sale de la pantalla antes de que la camara arranque, no se debe conectar
        var disposed = false

        providerFuture.addListener({
            if (disposed) return@addListener
            val provider = providerFuture.get()
            cameraProvider = provider

            // Preview y analisis con la misma proporcion (4:3), asi los dos ven la misma zona de la camara
            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()

            val preview = Preview.Builder().setResolutionSelector(resolutionSelector).build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                // Si ML Kit va lento, se descartan cuadros viejos y se analiza solo el mas reciente
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            val analyzer = TextAnalyzer(
                recognizer = recognizer,
                isPaused = pausedFlag,
                viewSize = { Size(previewView.width, previewView.height) },
                onResult = { text -> currentOnText(text) }
            )
            analysis.setAnalyzer(analysisExecutor, analyzer)

            provider.unbindAll()
            provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(context))

        // Al salir de la pantalla se libera la camara, el hilo y el reconocedor
        onDispose {
            disposed = true
            cameraProvider?.unbindAll()
            analysisExecutor.shutdown()
            recognizer.close()
        }
    }

    Box(modifier = modifier) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        // En pausa se muestra encima el cuadro congelado
        frozenFrame?.let { frame ->
            Image(
                bitmap = frame,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

// 4. ML Kit: recibe un cuadro de la camara y devuelve solo el texto que se ve en pantalla
private class TextAnalyzer(
    private val recognizer: TextRecognizer,
    private val isPaused: AtomicBoolean,
    private val viewSize: () -> Size,
    private val onResult: (String) -> Unit
) : ImageAnalysis.Analyzer {

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null || isPaused.get()) {
            imageProxy.close()
            return
        }
        val rotation = imageProxy.imageInfo.rotationDegrees
        val image = InputImage.fromMediaImage(mediaImage, rotation)

        // Tamano del cuadro ya enderezado (ML Kit devuelve las posiciones en ese sistema)
        val uprightSize = if (rotation % 180 == 0) {
            Size(imageProxy.width, imageProxy.height)
        } else {
            Size(imageProxy.height, imageProxy.width)
        }
        val visibleArea = visibleRect(uprightSize, viewSize())

        recognizer.process(image)
            .addOnSuccessListener { result ->
                // Solo las lineas cuyo centro esta dentro de la zona que muestra la app
                val visibleText = result.textBlocks
                    .flatMap { block -> block.lines }
                    .filter { line ->
                        val box = line.boundingBox
                        box != null && visibleArea.contains(box.centerX(), box.centerY())
                    }
                    .joinToString("\n") { line -> line.text }
                onResult(visibleText)
            }
            .addOnCompleteListener { imageProxy.close() }
    }

    // Zona del cuadro que se ve en el PreviewView con FILL_CENTER (centrada; los bordes quedan fuera)
    private fun visibleRect(image: Size, view: Size): Rect {
        if (view.width == 0 || view.height == 0) return Rect(0, 0, image.width, image.height)
        val scale = maxOf(
            view.width.toFloat() / image.width,
            view.height.toFloat() / image.height
        )
        val visibleWidth = (view.width / scale).toInt()
        val visibleHeight = (view.height / scale).toInt()
        val left = (image.width - visibleWidth) / 2
        val top = (image.height - visibleHeight) / 2
        return Rect(left, top, left + visibleWidth, top + visibleHeight)
    }
}