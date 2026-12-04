package com.example.concretetally.ocr

import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageProxy
import com.example.concretetally.data.ConcreteTally
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.text.Normalizer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

object TallyOcrParser {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    @OptIn(ExperimentalGetImage::class)
    suspend fun scanImageProxy(imageProxy: ImageProxy): ConcreteTally {
        val mediaImage = imageProxy.image ?: run {
            imageProxy.close()
            return ConcreteTally()
        }

        val inputImage = InputImage.fromMediaImage(
            mediaImage,
            imageProxy.imageInfo.rotationDegrees
        )

        return try {
            val visionText = suspendCoroutine { continuation ->
                recognizer.process(inputImage)
                    .addOnSuccessListener { continuation.resume(it) }
                    .addOnFailureListener { continuation.resumeWithException(it) }
            }
            parseBetonSevkFisi(visionText.text)
        } finally {
            imageProxy.close()
        }
    }

    private fun normalizeTurkish(input: String): String {
        val replaced = input
            .replace('İ', 'I')
            .replace('ı', 'i')
            .replace('Ş', 'S')
            .replace('ş', 's')
            .replace('Ğ', 'G')
            .replace('ğ', 'g')
            .replace('Ü', 'U')
            .replace('ü', 'u')
            .replace('Ö', 'O')
            .replace('ö', 'o')
            .replace('Ç', 'C')
            .replace('ç', 'c')
        return Normalizer.normalize(replaced, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
    }

    fun parseBetonSevkFisi(rawText: String): ConcreteTally {
        val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val normLines = lines.map { normalizeTurkish(it) }
        val normFull = normalizeTurkish(rawText)

        fun findAfterLabel(vararg labelPatterns: String, stopLabels: List<String> = emptyList()): String {
            for (pattern in labelPatterns) {
                val regex = Regex("(?i)$pattern\\s*[:\\-]?\\s*(.+)")
                for (i in normLines.indices) {
                    val match = regex.find(normLines[i])
                    if (match != null) {
                        var value = lines[i].substring(match.range.first).replace(
                            Regex("(?i)^.*?[:\\-]\\s*"), ""
                        ).trim()
                        // Remove label prefix if colon wasn't present
                        if (value.equals(lines[i], ignoreCase = true)) {
                            value = match.groupValues[1].trim()
                        }
                        for (stop in stopLabels) {
                            val stopIdx = normalizeTurkish(value).indexOf(stop, ignoreCase = true)
                            if (stopIdx > 0) {
                                value = value.substring(0, stopIdx).trim()
                            }
                        }
                        if (value.isNotBlank() && !isKnownLabel(value)) {
                            return value
                        } else if (i + 1 < lines.size && !isKnownLabel(lines[i + 1])) {
                            return lines[i + 1].trim()
                        }
                    }
                }
            }
            return ""
        }

        // Supplier header extraction
        val ureticiFirma = lines.firstOrNull {
            val n = normalizeTurkish(it).uppercase()
            n.contains("HAZIR BETON") || n.contains("BETON") && (n.contains("A.S") || n.contains("LTD"))
        } ?: ""

        val mersisNo = Regex("(?i)mersis\\s*no\\s*[:\\-]?\\s*([0-9\\s]{8,25})")
            .find(normFull)?.groupValues?.get(1)?.trim().orEmpty()
        val ticSicNo = Regex("(?i)tic\\.?\\s*sic\\.?\\s*no\\s*[:\\-]?\\s*([0-9A-Z\\-]{3,15})")
            .find(normFull)?.groupValues?.get(1)?.trim().orEmpty()
        val ureticiTel = Regex("(?i)(?:tlf|tel)\\s*[:\\-]?\\s*([0-9\\s()+\\-]{7,18})")
            .find(normFull)?.groupValues?.get(1)?.trim().orEmpty()

        // Dates & Waybill
        val irsaliyeNo = Regex("(?i)irsaliye\\s*no\\s*[:\\-]?\\s*([A-Z0-9\\-]{2,20})")
            .find(normFull)?.groupValues?.get(1)?.trim()
            ?: findAfterLabel("irsaliye no")

        val allDates = Regex("\\b(\\d{1,2}[./-]\\d{1,2}[./-]\\d{2,4})\\b")
            .findAll(normFull).map { it.groupValues[1] }.toList()

        val duzenlemeTarihi = Regex("(?i)duzenleme\\s*tarihi\\s*[:\\-]?\\s*(\\d{1,2}[./-]\\d{1,2}[./-]\\d{2,4})")
            .find(normFull)?.groupValues?.get(1) ?: allDates.getOrElse(0) { "" }

        val fiiliSevkTarihi = Regex("(?i)fiili\\s*sevk\\s*tarihi\\s*[:\\-]?\\s*(\\d{1,2}[./-]\\d{1,2}[./-]\\d{2,4})")
            .find(normFull)?.groupValues?.get(1) ?: allDates.getOrElse(1) { duzenlemeTarihi }

        val uretimTarihi = Regex("(?i)uretim\\s*tarihi\\s*[:\\-]?\\s*(\\d{1,2}[./-]\\d{1,2}[./-]\\d{2,4})")
            .find(normFull)?.groupValues?.get(1) ?: allDates.getOrElse(2) { duzenlemeTarihi }

        val uretimSaati = Regex("(?i)uretim\\s*saati\\s*[:\\-]?\\s*(\\d{1,2}:\\d{2}(?::\\d{2})?)")
            .find(normFull)?.groupValues?.get(1)
            ?: Regex("\\b(\\d{1,2}:\\d{2}:\\d{2})\\b").find(normFull)?.groupValues?.get(1).orEmpty()

        // Customer & Site
        val musteriAdi = findAfterLabel("musteri adi", stopLabels = listOf("MUSTERI ADRES", "VERGI"))
        val musteriAdres = findAfterLabel("musteri adres", stopLabels = listOf("VERGI"))
        val vergiDairesi = findAfterLabel("vergi dairesi", stopLabels = listOf("VERGI NO"))
        val vergiNo = findAfterLabel("vergi no", stopLabels = listOf("SANTIYE"))
        val santiyeAdi = findAfterLabel("santiye adi", stopLabels = listOf("SANTIYE ADRES", "BETON"))
        val santiyeAdres = findAfterLabel("santiye adres", stopLabels = listOf("BETON"))

        // Concrete Specs
        val betonSinifi = Regex("(?i)beton\\s*sinifi\\s*[:\\-]?\\s*([A-Z0-9/]+)")
            .find(normFull)?.groupValues?.get(1)
            ?: Regex("\\b(C\\d{2}(?:/\\d{2})?)\\b").find(normFull)?.groupValues?.get(1).orEmpty()

        val betonKodu = Regex("(?i)beton\\s*kodu\\s*[:\\-]?\\s*([A-Z0-9/\\-]+)")
            .find(normFull)?.groupValues?.get(1).orEmpty()

        val dokumSekli = findAfterLabel("dokum sekli", stopLabels = listOf("BETON MIKTARI", "POMPA"))

        val miktarStr = Regex("(?i)beton\\s*miktari\\s*[:\\-]?\\s*(\\d{1,3}(?:[.,]\\d{1,2})?)")
            .find(normFull)?.groupValues?.get(1)?.replace(',', '.')
            ?: findAfterLabel("beton miktari").replace(',', '.')
        val betonMiktari = miktarStr.toDoubleOrNull() ?: 0.0

        val basincDayanimi = Regex("(?i)b\\.?\\s*dayanim\\s*[:\\-]?\\s*([A-Z0-9/]+)")
            .find(normFull)?.groupValues?.get(1).orEmpty()

        val uyumluluk7_28 = Regex("(?i)7/28\\s*uyumlu\\s*[:\\-]?\\s*([0-9.,]+)")
            .find(normFull)?.groupValues?.get(1).orEmpty()

        val cevreselEtki = findAfterLabel("cevresel etki", stopLabels = listOf("CIMENTO", "KIVAM"))
        val cimentoTipi = findAfterLabel("cimento tipi", stopLabels = listOf("KIVAM", "M. KATKI", "M KATKI"))
        val kivamSinifi = Regex("(?i)kivam\\s*sinifi\\s*[:\\-]?\\s*([A-Z0-9]+)")
            .find(normFull)?.groupValues?.get(1).orEmpty()

        val mineralKatkiTipi = findAfterLabel("m\\.?\\s*katki\\s*tipi", stopLabels = listOf("DMAX", "K. KATKI", "K KATKI"))
        val dmax = findAfterLabel("dmax", stopLabels = listOf("K. KATKI", "KLORUR"))
        val kimyasalKatkiTipi = findAfterLabel("k\\.?\\s*katki\\s*tipi", stopLabels = listOf("KLORUR", "ILAVE"))

        val klorurIcerigi = Regex("(?i)klorur\\s*icerigi\\s*[:\\-]?\\s*([0-9.,]+)")
            .find(normFull)?.groupValues?.get(1).orEmpty()

        val ilaveKatki = findAfterLabel("ilave katki", stopLabels = listOf("YOGUNLUK", "URETIM"))
        val yogunluk = Regex("(?i)yogunluk\\s*[:\\-]?\\s*([A-Z0-9.,]+)")
            .find(normFull)?.groupValues?.get(1).orEmpty()

        // Fleet & Drivers
        val pompaPlaka = Regex("(?i)pompa\\s*plaka\\s*[:\\-]?\\s*(\\d{2}\\s*[A-Z]{1,3}\\s*\\d{2,4})")
            .find(normFull)?.groupValues?.get(1).orEmpty()
        val pompaSoforu = findAfterLabel("pompa soforu", stopLabels = listOf("MIKSER"))

        val mikserPlaka = Regex("(?i)mikser\\s*plaka\\s*[:\\-]?\\s*(\\d{2}\\s*[A-Z]{1,3}\\s*\\d{2,4})")
            .find(normFull)?.groupValues?.get(1)
            ?: Regex("\\b(\\d{2}\\s+[A-Z]{1,3}\\s+\\d{2,4})\\b").find(normFull)?.groupValues?.get(1).orEmpty()

        val mikserSoforu = findAfterLabel("mikser soforu", stopLabels = listOf("B. DAYANIM", "DAYANIM", "7/28"))

        // Site timings & signoff
        val santiyeVarisSaati = findAfterLabel("santiye varis saati", stopLabels = listOf("BOSALTMA"))
        val bosaltmaBaslama = findAfterLabel("bosaltma baslama", stopLabels = listOf("BOSALTMA BITIRME"))
        val bosaltmaBitirme = findAfterLabel("bosaltma bitirme", stopLabels = listOf("TESLIM"))
        val teslimEden = findAfterLabel("teslim eden", stopLabels = listOf("TESLIM ALAN"))
        val teslimAlan = findAfterLabel("teslim alan")

        return ConcreteTally(
            ureticiFirma = ureticiFirma,
            ureticiAdres = "",
            mersisNo = mersisNo,
            ticSicNo = ticSicNo,
            ureticiVergiInfo = "",
            ureticiTelefon = ureticiTel,
            irsaliyeNo = irsaliyeNo,
            duzenlemeTarihi = duzenlemeTarihi,
            fiiliSevkTarihi = fiiliSevkTarihi,
            uretimTarihi = uretimTarihi,
            uretimSaati = uretimSaati,
            musteriAdi = musteriAdi,
            musteriAdres = musteriAdres,
            vergiDairesi = vergiDairesi,
            vergiNo = vergiNo,
            santiyeAdi = santiyeAdi,
            santiyeAdres = santiyeAdres,
            betonSinifi = betonSinifi,
            betonKodu = betonKodu,
            dokumSekli = dokumSekli,
            betonMiktari = betonMiktari,
            basincDayanimi = basincDayanimi,
            uyumluluk7_28 = uyumluluk7_28,
            cevreselEtki = cevreselEtki,
            cimentoTipi = cimentoTipi,
            kivamSinifi = kivamSinifi,
            mineralKatkiTipi = mineralKatkiTipi,
            dmax = dmax,
            kimyasalKatkiTipi = kimyasalKatkiTipi,
            klorurIcerigi = klorurIcerigi,
            ilaveKatki = ilaveKatki,
            yogunluk = yogunluk,
            pompaPlaka = pompaPlaka,
            pompaSoforu = pompaSoforu,
            mikserPlaka = mikserPlaka,
            mikserSoforu = mikserSoforu,
            santiyeVarisSaati = santiyeVarisSaati,
            bosaltmaBaslama = bosaltmaBaslama,
            bosaltmaBitirme = bosaltmaBitirme,
            teslimEden = teslimEden,
            teslimAlan = teslimAlan,
            rawOcrText = rawText
        )
    }

    private fun isKnownLabel(text: String): Boolean {
        val n = normalizeTurkish(text).uppercase()
        val labels = listOf(
            "IRSALIYE NO", "DUZENLEME TARIHI", "FIILI SEVK", "URETIM SAATI", "URETIM TARIHI",
            "MUSTERI ADI", "MUSTERI ADRES", "VERGI DAIRESI", "VERGI NO", "SANTIYE ADI",
            "SANTIYE ADRES", "BETON SINIFI", "BETON KODU", "DOKUM SEKLI", "BETON MIKTARI",
            "POMPA PLAKA", "POMPA SOFORU", "MIKSER PLAKA", "MIKSER SOFORU", "DAYANIM",
            "7/28 UYUMLU", "CEVRESEL ETKI", "CIMENTO TIPI", "KIVAM SINIFI", "KATKI TIPI",
            "DMAX", "KLORUR ICERIGI", "ILAVE KATKI", "YOGUNLUK", "SANTIYE VARIS",
            "BOSALTMA BASLAMA", "BOSALTMA BITIRME", "TESLIM EDEN", "TESLIM ALAN"
        )
        return labels.any { n.startsWith(it) }
    }
}
