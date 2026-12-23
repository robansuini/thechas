package app.chas.cleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class MemesTest {

    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test fun cameraShapesIncludeStandardAndDslrRatios() {
        assertTrue(MemeScoring.isCameraShape(4.0 / 3.0))
        assertTrue(MemeScoring.isCameraShape(16.0 / 9.0))
        assertTrue(MemeScoring.isCameraShape(3.0 / 2.0))
        assertTrue(MemeScoring.isCameraShape(5.0 / 4.0))
        assertFalse(MemeScoring.isCameraShape(1.0))
        assertFalse(MemeScoring.isCameraShape(2.2))
    }

    @Test fun headerScoreProtectsFamilyPhotosSentToTwoGroups() {
        val family = MemeScoring.headerScore(
            w = 1600, h = 1200, size = 220_000L, graphicFormat = false,
            screenRatio = 2.1, copies = 2, burstSize = 0
        )
        assertTrue("expected negative score for 4:3 1600px photo in 2 groups, got $family", family < 0)

        val album = MemeScoring.headerScore(
            w = 1600, h = 1200, size = 220_000L, graphicFormat = false,
            screenRatio = 2.1, copies = 1, burstSize = 6
        )
        assertTrue("expected strongly negative score for album photo, got $album", album <= -4)
    }

    @Test fun headerScoreNeverAutoFlagsSquareOrSmallPhotoAsSure() {
        val squarePhoto = MemeScoring.headerScore(
            w = 1000, h = 1000, size = 180_000L, graphicFormat = false,
            screenRatio = 2.1, copies = 1, burstSize = 0
        )
        assertTrue("square photo should stay below SURE_SCORE, got $squarePhoto", squarePhoto < MemeScoring.SURE_SCORE)

        val pngScreenshot = MemeScoring.headerScore(
            w = 1080, h = 2340, size = 90_000L, graphicFormat = true,
            screenRatio = 2.16, copies = 1, burstSize = 0
        )
        assertTrue("PNG screenshot should score higher than square photo", pngScreenshot > squarePhoto)
        assertTrue(pngScreenshot < MemeScoring.SURE_SCORE)
    }

    @Test fun detectBurstsGroupsCloseCameraPhotosWithSimilarRatios() {
        val base = 1_700_000_000_000L
        val names = arrayOf(
            "IMG-20260715-WA0001.jpg",
            "IMG-20260715-WA0002.jpg",
            "IMG-20260715-WA0003.jpg",
            "IMG-20260715-WA0004.jpg",
            "IMG-20260715-WA0005.jpg", // different ratio (square meme dropped in the middle)
            "IMG-20260720-WA0001.jpg", // days later, alone
        )
        val mtimes = longArrayOf(
            base,
            base + 20_000L,
            base + 45_000L,
            base + 70_000L,
            base + 80_000L,
            base + 5 * 86_400_000L,
        )
        val ratios = doubleArrayOf(1.33, 1.34, 1.33, 1.35, 1.00, 1.33)

        val bursts = MemeScoring.detectBursts(names, mtimes, ratios)
        assertEquals(4, bursts[0])
        assertEquals(4, bursts[1])
        assertEquals(4, bursts[2])
        assertEquals(4, bursts[3])
        assertEquals(0, bursts[4]) // square outlier is NOT protected by the 4:3 family album
        assertEquals(0, bursts[5]) // arrived alone days later
    }

    @Test fun captionBarWithTextIsDetectedWhileCleanSkyIsNot() {
        val w = 128
        val h = 128

        // Case 1: Classic meme with flat white top bar containing dark text strokes over a textured photo
        val memePx = IntArray(w * h)
        val rnd = Random(42)
        for (y in 0 until h) {
            for (x in 0 until w) {
                memePx[y * w + x] = if (y < h / 4) {
                    // Two rows of alternating dark/light strokes simulating caption letters
                    if (y in 10..18 && x in 16..112 && (x / 2) % 2 == 0) rgb(15, 15, 15)
                    else rgb(252, 252, 252)
                } else {
                    // Busy textured lower photo area
                    rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
                }
            }
        }
        val memeAnalysis = MemeScoring.analyzePixels(memePx, w, h)
        assertTrue("expected hasTextBand for white caption bar with text", memeAnalysis.hasTextBand)
        assertTrue("expected synthetic cues", memeAnalysis.hasSyntheticCues)
        assertTrue("expected high meme pixel score, got ${memeAnalysis.score()}", memeAnalysis.score() >= 4)

        // Case 2: Beach photo with bright smooth sky gradient (NO text strokes) over textured sea/sand
        val skyPx = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                skyPx[y * w + x] = if (y < h / 4) {
                    val v = (200 + y + rnd.nextInt(14) - 7).coerceIn(0, 255)
                    val b = (225 + y / 2 + rnd.nextInt(14) - 7).coerceIn(0, 255)
                    rgb(v, v + 5.coerceAtMost(255 - v), b)
                } else {
                    val baseR = (100 + (y * 2) % 80 + rnd.nextInt(40) - 20).coerceIn(0, 255)
                    val baseG = (120 + (x * 3) % 70 + rnd.nextInt(40) - 20).coerceAtLeast(0).coerceAtMost(255)
                    val baseB = (90 + ((x + y) * 2) % 90 + rnd.nextInt(40) - 20).coerceIn(0, 255)
                    rgb(baseR, baseG, baseB)
                }
            }
        }
        val skyAnalysis = MemeScoring.analyzePixels(skyPx, w, h)
        assertFalse("smooth bright sky must not trigger hasTextBand", skyAnalysis.hasTextBand)
        assertFalse("smooth bright sky must not trigger solid border", skyAnalysis.hasSolidBorder)
        assertTrue("expected low score for beach photo, got ${skyAnalysis.score()}", skyAnalysis.score() <= 1)
    }

    @Test fun solidLetterboxBorderScoresAsSyntheticMeme() {
        val w = 128
        val h = 128
        val px = IntArray(w * h)
        val rnd = Random(7)
        for (y in 0 until h) {
            for (x in 0 until w) {
                px[y * w + x] = if (y < 14 || y >= h - 14) rgb(10, 10, 10)
                else rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
            }
        }
        val a = MemeScoring.analyzePixels(px, w, h)
        assertTrue(a.hasSolidBorder)
        assertTrue(a.hasSyntheticCues)
        assertTrue(a.score() >= 3)
    }

    @Test fun faceBonusIsSuppressedWhenSyntheticMemeCuesExist() {
        assertEquals(-2, MemeScoring.faceBonus(faceCount = 3, hasSyntheticCues = false))
        assertEquals(-1, MemeScoring.faceBonus(faceCount = 1, hasSyntheticCues = false))
        assertEquals(0, MemeScoring.faceBonus(faceCount = 0, hasSyntheticCues = false))
        // Reaction meme with a text caption bar must NOT get a photo protection bonus
        assertEquals(0, MemeScoring.faceBonus(faceCount = 3, hasSyntheticCues = true))
    }

    @Test fun stickersAreExcludedFromMemesWhileGifsStayInSure() {
        val idx = FileIndex()
        val stickerDir = idx.addDir("/s/WhatsApp Stickers", F.WA or F.WA_STICKERS)
        val gifDir = idx.addDir("/s/WhatsApp Animated Gifs", F.WA or F.WA_GIFS)
        idx.add(stickerDir, "STK-1.webp", 20_000L, 1_000_000L, F.WA or F.WA_STICKERS or F.K_IMAGE)
        idx.add(gifDir, "VID-1.mp4", 40_000L, 1_000_000L, F.WA or F.WA_GIFS or F.K_VIDEO)
        idx.seal()

        val res = MemeFinder(idx, null, 2.0).run()!!
        assertFalse(res.sure.get(0))
        assertFalse(res.maybe.get(0))
        assertTrue(res.sure.get(1))
        assertFalse(res.maybe.get(1))
    }
}
