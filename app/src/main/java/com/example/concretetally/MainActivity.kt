package com.example.concretetally

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.concretetally.data.AppDatabase
import com.example.concretetally.data.ConcreteTally
import com.example.concretetally.data.TallyDao
import com.example.concretetally.export.ExcelExporter
import com.example.concretetally.ocr.TallyOcrParser
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dao = AppDatabase.getInstance(this).tallyDao()

        setContent {
            MaterialTheme {
                MainAppScaffold(dao = dao)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainAppScaffold(dao: TallyDao) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) }
    var editingTally by remember { mutableStateOf<ConcreteTally?>(null) }
    var isNewEntry by remember { mutableStateOf(false) }

    val allTallies by dao.getAllTallies().collectAsState(initial = emptyList())
    val totalAllVolume = remember(allTallies) { allTallies.sumOf { it.betonMiktari } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Beton Sevk Fişi Takip", fontWeight = FontWeight.Bold)
                        Text(
                            "Toplam: %.2f m³ (${allTallies.size} Fiş)".format(totalAllVolume),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                },
                actions = {
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                val rows = dao.getAllForExport()
                                if (rows.isEmpty()) {
                                    Toast.makeText(context, "Dışa aktarılacak fiş yok", Toast.LENGTH_SHORT).show()
                                } else {
                                    ExcelExporter.exportAndShare(context, rows, "Tum_Beton_Sevk_Fisleri")
                                }
                            }
                        },
                        modifier = Modifier.padding(end = 8.dp)
                    ) {
                        Icon(Icons.Default.FileDownload, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Tüm Excel")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.CameraAlt, contentDescription = null) },
                    label = { Text("Fiş Tara") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Search, contentDescription = null) },
                    label = { Text("Ara & Excel") }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (selectedTab) {
                0 -> ScanScreen(
                    tallies = allTallies,
                    onScannedOrManual = { tally ->
                        editingTally = tally
                        isNewEntry = true
                    },
                    onSelectTally = { tally ->
                        editingTally = tally
                        isNewEntry = false
                    },
                    onDeleteTally = { tally ->
                        scope.launch { dao.delete(tally) }
                    }
                )
                1 -> SearchScreen(
                    dao = dao,
                    onSelectTally = { tally ->
                        editingTally = tally
                        isNewEntry = false
                    },
                    onDeleteTally = { tally ->
                        scope.launch { dao.delete(tally) }
                    }
                )
            }
        }

        editingTally?.let { tally ->
            TallyFullFormDialog(
                initialTally = tally,
                isNew = isNewEntry,
                onDismiss = { editingTally = null },
                onSave = { saved ->
                    scope.launch {
                        if (isNewEntry) dao.insert(saved) else dao.update(saved)
                        editingTally = null
                        Toast.makeText(context, "Fiş kaydedildi", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        }
    }
}

@Composable
fun ScanScreen(
    tallies: List<ConcreteTally>,
    onScannedOrManual: (ConcreteTally) -> Unit,
    onSelectTally: (ConcreteTally) -> Unit,
    onDeleteTally: (ConcreteTally) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPermission = granted }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var isScanning by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        // Camera Viewport
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.46f)
        ) {
            if (hasCameraPermission) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        val previewView = PreviewView(ctx)
                        val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                        cameraProviderFuture.addListener({
                            val cameraProvider = cameraProviderFuture.get()
                            val preview = Preview.Builder().build().also {
                                it.surfaceProvider = previewView.surfaceProvider
                            }
                            val capture = ImageCapture.Builder()
                                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                                .build()
                            imageCapture = capture

                            cameraProvider.unbindAll()
                            cameraProvider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                capture
                            )
                        }, ContextCompat.getMainExecutor(ctx))
                        previewView
                    }
                )

                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            val capture = imageCapture ?: return@Button
                            isScanning = true
                            capture.takePicture(
                                ContextCompat.getMainExecutor(context),
                                object : ImageCapture.OnImageCapturedCallback() {
                                    override fun onCaptureSuccess(image: ImageProxy) {
                                        scope.launch {
                                            val parsed = TallyOcrParser.scanImageProxy(image)
                                            isScanning = false
                                            onScannedOrManual(parsed)
                                        }
                                    }

                                    override fun onError(exception: ImageCaptureException) {
                                        isScanning = false
                                        Toast.makeText(context, "Kamera çekimi başarısız", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        },
                        enabled = !isScanning
                    ) {
                        Icon(Icons.Default.CameraAlt, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (isScanning) "Okunuyor..." else "Fişi Tara")
                    }

                    FilledTonalButton(onClick = { onScannedOrManual(ConcreteTally()) }) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Manuel")
                    }
                }
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("Kamera İzni Ver")
                    }
                }
            }
        }

        HorizontalDivider()

        // Saved Tallies List
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.54f),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(tallies, key = { it.id }) { item ->
                TallySummaryCard(
                    tally = item,
                    onClick = { onSelectTally(item) },
                    onDelete = { onDeleteTally(item) }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    dao: TallyDao,
    onSelectTally: (ConcreteTally) -> Unit,
    onDeleteTally: (ConcreteTally) -> Unit
) {
    val context = LocalContext.current
    var tallyNumberQuery by remember { mutableStateOf("") }
    var dateQuery by remember { mutableStateOf("") }
    var showDatePicker by remember { mutableStateOf(false) }

    val results by remember(tallyNumberQuery, dateQuery) {
        dao.searchTallies(tallyNumberQuery.trim(), dateQuery.trim())
    }.collectAsState(initial = emptyList())

    val filteredVolume = remember(results) { results.sumOf { it.betonMiktari } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Fiş Ara (İrsaliye No veya Tarih)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

        OutlinedTextField(
            value = tallyNumberQuery,
            onValueChange = { tallyNumberQuery = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("İrsaliye No (Örn: 88924)") },
            leadingIcon = { Icon(Icons.Default.Numbers, contentDescription = null) },
            trailingIcon = {
                if (tallyNumberQuery.isNotEmpty()) {
                    IconButton(onClick = { tallyNumberQuery = "" }) {
                        Icon(Icons.Default.Clear, contentDescription = "Temizle")
                    }
                }
            }
        )

        OutlinedTextField(
            value = dateQuery,
            onValueChange = { dateQuery = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Tarih (Örn: 3.12.2026 veya 12.2026)") },
            leadingIcon = { Icon(Icons.Default.DateRange, contentDescription = null) },
            trailingIcon = {
                Row {
                    if (dateQuery.isNotEmpty()) {
                        IconButton(onClick = { dateQuery = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "Temizle")
                        }
                    }
                    IconButton(onClick = { showDatePicker = true }) {
                        Icon(Icons.Default.CalendarMonth, contentDescription = "Takvimden Seç")
                    }
                }
            }
        )

        // Summary & Filtered Excel Export Bar
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        "${results.size} Fiş Bulundu",
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "Filtreli Toplam: %.2f m³".format(filteredVolume),
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                Button(
                    onClick = {
                        if (results.isEmpty()) {
                            Toast.makeText(context, "Dışa aktarılacak sonuç yok", Toast.LENGTH_SHORT).show()
                        } else {
                            ExcelExporter.exportAndShare(context, results, "Filtreli_Beton_Fisleri")
                        }
                    }
                ) {
                    Icon(Icons.Default.FileDownload, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Sonuçları Excel")
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(results, key = { it.id }) { item ->
                TallySummaryCard(
                    tally = item,
                    onClick = { onSelectTally(item) },
                    onDelete = { onDeleteTally(item) }
                )
            }
        }
    }

    if (showDatePicker) {
        val datePickerState = rememberDatePickerState()
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    datePickerState.selectedDateMillis?.let { millis ->
                        val localDate = Instant.ofEpochMilli(millis)
                            .atZone(ZoneId.systemDefault())
                            .toLocalDate()
                        dateQuery = localDate.format(DateTimeFormatter.ofPattern("d.M.yyyy"))
                    }
                    showDatePicker = false
                }) {
                    Text("Seç")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("İptal") }
            }
        ) {
            DatePicker(state = datePickerState)
        }
    }
}

@Composable
fun TallySummaryCard(
    tally: ConcreteTally,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "İrsaliye #${tally.irsaliyeNo.ifBlank { "-" }} • ${tally.duzenlemeTarihi.ifBlank { tally.fiiliSevkTarihi.ifBlank { "Tarihsiz" } }}",
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "${tally.musteriAdi.ifBlank { "Müşteri -" }} | Şantiye: ${tally.santiyeAdi.ifBlank { "-" }}",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Miktar: ${tally.betonMiktari} m³ | Sınıf: ${tally.betonSinifi.ifBlank { "-" }} | Mikser: ${tally.mikserPlaka.ifBlank { "-" }}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "Sil")
            }
        }
    }
}

@Composable
fun TallyFullFormDialog(
    initialTally: ConcreteTally,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (ConcreteTally) -> Unit
) {
    var irsaliyeNo by remember { mutableStateOf(initialTally.irsaliyeNo) }
    var duzenlemeTarihi by remember { mutableStateOf(initialTally.duzenlemeTarihi) }
    var fiiliSevkTarihi by remember { mutableStateOf(initialTally.fiiliSevkTarihi) }
    var uretimTarihi by remember { mutableStateOf(initialTally.uretimTarihi) }
    var uretimSaati by remember { mutableStateOf(initialTally.uretimSaati) }

    var musteriAdi by remember { mutableStateOf(initialTally.musteriAdi) }
    var musteriAdres by remember { mutableStateOf(initialTally.musteriAdres) }
    var vergiDairesi by remember { mutableStateOf(initialTally.vergiDairesi) }
    var vergiNo by remember { mutableStateOf(initialTally.vergiNo) }
    var santiyeAdi by remember { mutableStateOf(initialTally.santiyeAdi) }
    var santiyeAdres by remember { mutableStateOf(initialTally.santiyeAdres) }

    var betonSinifi by remember { mutableStateOf(initialTally.betonSinifi) }
    var betonKodu by remember { mutableStateOf(initialTally.betonKodu) }
    var dokumSekli by remember { mutableStateOf(initialTally.dokumSekli) }
    var betonMiktari by remember {
        mutableStateOf(if (initialTally.betonMiktari == 0.0 && isNew) "" else initialTally.betonMiktari.toString())
    }
    var basincDayanimi by remember { mutableStateOf(initialTally.basincDayanimi) }
    var uyumluluk7_28 by remember { mutableStateOf(initialTally.uyumluluk7_28) }
    var cevreselEtki by remember { mutableStateOf(initialTally.cevreselEtki) }
    var cimentoTipi by remember { mutableStateOf(initialTally.cimentoTipi) }
    var kivamSinifi by remember { mutableStateOf(initialTally.kivamSinifi) }
    var mineralKatkiTipi by remember { mutableStateOf(initialTally.mineralKatkiTipi) }
    var dmax by remember { mutableStateOf(initialTally.dmax) }
    var kimyasalKatkiTipi by remember { mutableStateOf(initialTally.kimyasalKatkiTipi) }
    var klorurIcerigi by remember { mutableStateOf(initialTally.klorurIcerigi) }
    var ilaveKatki by remember { mutableStateOf(initialTally.ilaveKatki) }
    var yogunluk by remember { mutableStateOf(initialTally.yogunluk) }

    var pompaPlaka by remember { mutableStateOf(initialTally.pompaPlaka) }
    var pompaSoforu by remember { mutableStateOf(initialTally.pompaSoforu) }
    var mikserPlaka by remember { mutableStateOf(initialTally.mikserPlaka) }
    var mikserSoforu by remember { mutableStateOf(initialTally.mikserSoforu) }

    var santiyeVarisSaati by remember { mutableStateOf(initialTally.santiyeVarisSaati) }
    var bosaltmaBaslama by remember { mutableStateOf(initialTally.bosaltmaBaslama) }
    var bosaltmaBitirme by remember { mutableStateOf(initialTally.bosaltmaBitirme) }
    var teslimEden by remember { mutableStateOf(initialTally.teslimEden) }
    var teslimAlan by remember { mutableStateOf(initialTally.teslimAlan) }

    var ureticiFirma by remember { mutableStateOf(initialTally.ureticiFirma) }
    var mersisNo by remember { mutableStateOf(initialTally.mersisNo) }
    var ticSicNo by remember { mutableStateOf(initialTally.ticSicNo) }
    var ureticiTelefon by remember { mutableStateOf(initialTally.ureticiTelefon) }

    var showRawOcr by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "Beton Sevk Fişini Doğrula" else "Fiş Detayları & Düzenle") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SectionHeader("1. İrsaliye & Tarih Bilgileri")
                FormField("İrsaliye No", irsaliyeNo) { irsaliyeNo = it }
                FormField("Düzenleme Tarihi", duzenlemeTarihi) { duzenlemeTarihi = it }
                FormField("Fiili Sevk Tarihi", fiiliSevkTarihi) { fiiliSevkTarihi = it }
                FormField("Üretim Tarihi", uretimTarihi) { uretimTarihi = it }
                FormField("Üretim Saati", uretimSaati) { uretimSaati = it }

                SectionHeader("2. Müşteri & Şantiye")
                FormField("Müşteri Adı", musteriAdi) { musteriAdi = it }
                FormField("Müşteri Adres", musteriAdres) { musteriAdres = it }
                FormField("Vergi Dairesi", vergiDairesi) { vergiDairesi = it }
                FormField("Vergi No", vergiNo) { vergiNo = it }
                FormField("Şantiye Adı", santiyeAdi) { santiyeAdi = it }
                FormField("Şantiye Adres", santiyeAdres) { santiyeAdres = it }

                SectionHeader("3. Beton & Teknik Özellikler")
                FormField("Beton Sınıfı", betonSinifi) { betonSinifi = it }
                FormField("Beton Kodu", betonKodu) { betonKodu = it }
                FormField("Döküm Şekli", dokumSekli) { dokumSekli = it }
                OutlinedTextField(
                    value = betonMiktari,
                    onValueChange = { betonMiktari = it },
                    label = { Text("Beton Miktarı (m³)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                FormField("B. Dayanım", basincDayanimi) { basincDayanimi = it }
                FormField("7/28 Uyumlu", uyumluluk7_28) { uyumluluk7_28 = it }
                FormField("Çevresel Etki", cevreselEtki) { cevreselEtki = it }
                FormField("Çimento Tipi", cimentoTipi) { cimentoTipi = it }
                FormField("Kıvam Sınıfı", kivamSinifi) { kivamSinifi = it }
                FormField("M. Katkı Tipi", mineralKatkiTipi) { mineralKatkiTipi = it }
                FormField("Dmax", dmax) { dmax = it }
                FormField("K. Katkı Tipi", kimyasalKatkiTipi) { kimyasalKatkiTipi = it }
                FormField("Klorür İçeriği", klorurIcerigi) { klorurIcerigi = it }
                FormField("İlave Katkı", ilaveKatki) { ilaveKatki = it }
                FormField("Yoğunluk", yogunluk) { yogunluk = it }

                SectionHeader("4. Pompa & Mikser Bilgileri")
                FormField("Pompa Plaka", pompaPlaka) { pompaPlaka = it }
                FormField("Pompa Şoförü", pompaSoforu) { pompaSoforu = it }
                FormField("Mikser Plaka", mikserPlaka) { mikserPlaka = it }
                FormField("Mikser Şoförü", mikserSoforu) { mikserSoforu = it }

                SectionHeader("5. Şantiye Saatleri & Teslim")
                FormField("Şantiye Varış Saati", santiyeVarisSaati) { santiyeVarisSaati = it }
                FormField("Boşaltma Başlama", bosaltmaBaslama) { bosaltmaBaslama = it }
                FormField("Boşaltma Bitirme", bosaltmaBitirme) { bosaltmaBitirme = it }
                FormField("Teslim Eden", teslimEden) { teslimEden = it }
                FormField("Teslim Alan", teslimAlan) { teslimAlan = it }

                SectionHeader("6. Üretici Firma Bilgileri")
                FormField("Üretici Firma", ureticiFirma) { ureticiFirma = it }
                FormField("Mersis No", mersisNo) { mersisNo = it }
                FormField("Tic. Sic. No", ticSicNo) { ticSicNo = it }
                FormField("Üretici Telefon", ureticiTelefon) { ureticiTelefon = it }

                if (initialTally.rawOcrText.isNotBlank()) {
                    TextButton(onClick = { showRawOcr = !showRawOcr }) {
                        Text(if (showRawOcr) "Ham OCR Metnini Gizle" else "Ham OCR Metnini Göster")
                    }
                    if (showRawOcr) {
                        Text(
                            text = initialTally.rawOcrText,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(
                    initialTally.copy(
                        irsaliyeNo = irsaliyeNo.trim(),
                        duzenlemeTarihi = duzenlemeTarihi.trim(),
                        fiiliSevkTarihi = fiiliSevkTarihi.trim(),
                        uretimTarihi = uretimTarihi.trim(),
                        uretimSaati = uretimSaati.trim(),
                        musteriAdi = musteriAdi.trim(),
                        musteriAdres = musteriAdres.trim(),
                        vergiDairesi = vergiDairesi.trim(),
                        vergiNo = vergiNo.trim(),
                        santiyeAdi = santiyeAdi.trim(),
                        santiyeAdres = santiyeAdres.trim(),
                        betonSinifi = betonSinifi.trim(),
                        betonKodu = betonKodu.trim(),
                        dokumSekli = dokumSekli.trim(),
                        betonMiktari = betonMiktari.replace(',', '.').toDoubleOrNull() ?: 0.0,
                        basincDayanimi = basincDayanimi.trim(),
                        uyumluluk7_28 = uyumluluk7_28.trim(),
                        cevreselEtki = cevreselEtki.trim(),
                        cimentoTipi = cimentoTipi.trim(),
                        kivamSinifi = kivamSinifi.trim(),
                        mineralKatkiTipi = mineralKatkiTipi.trim(),
                        dmax = dmax.trim(),
                        kimyasalKatkiTipi = kimyasalKatkiTipi.trim(),
                        klorurIcerigi = klorurIcerigi.trim(),
                        ilaveKatki = ilaveKatki.trim(),
                        yogunluk = yogunluk.trim(),
                        pompaPlaka = pompaPlaka.trim(),
                        pompaSoforu = pompaSoforu.trim(),
                        mikserPlaka = mikserPlaka.trim(),
                        mikserSoforu = mikserSoforu.trim(),
                        santiyeVarisSaati = santiyeVarisSaati.trim(),
                        bosaltmaBaslama = bosaltmaBaslama.trim(),
                        bosaltmaBitirme = bosaltmaBitirme.trim(),
                        teslimEden = teslimEden.trim(),
                        teslimAlan = teslimAlan.trim(),
                        ureticiFirma = ureticiFirma.trim(),
                        mersisNo = mersisNo.trim(),
                        ticSicNo = ticSicNo.trim(),
                        ureticiTelefon = ureticiTelefon.trim()
                    )
                )
            }) {
                Text("Kaydet")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("İptal") }
        }
    )
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 6.dp)
    )
}

@Composable
private fun FormField(label: String, value: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true
    )
}
