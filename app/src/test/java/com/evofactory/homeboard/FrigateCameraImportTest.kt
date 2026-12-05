package com.evofactory.homeboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The TV's "Import from Frigate" against the configuration `mock_frigate.py` gives, as the iPad's `testFrigateImport` reads it */
class FrigateCameraImportTest {
    // As mock_frigate.py's /api/config: front_door reads its relays, driveway its camera directly (also
    // a go2rtc stream: cam265), back_garden its camera only, and the garage stream has no Frigate camera
    private val config = """
        {"cameras": {
          "front_door": {"ffmpeg": {"inputs": [
            {"path": "rtsp://127.0.0.1:8654/cam264", "roles": ["record"]},
            {"path": "rtsp://127.0.0.1:8654/cam264_sub", "roles": ["detect"]}]}},
          "driveway": {"ffmpeg": {"inputs": [{"path": "rtsp://*:*@192.168.1.65:554/h265", "roles": ["record", "detect"]}]}},
          "back_garden": {"ffmpeg": {"inputs": [
            {"path": "rtsp://*:*@192.168.1.80:554/main", "roles": ["record"]},
            {"path": "rtsp://*:*@192.168.1.80:554/sub", "roles": ["detect"]}]}}},
         "go2rtc": {
          "rtsp": {"listen": ":8654", "username": "relay", "password": "relay pass"},
          "streams": {
            "cam264": ["rtsp://*:*@192.168.1.64:554/Streaming/Channels/101"],
            "cam264_sub": ["ffmpeg:rtsp://*:*@192.168.1.64:554/Streaming/Channels/102#video=copy"],
            "cam265": "rtsp://*:*@192.168.1.65:554/h265",
            "garage": ["rtsp://*:*@192.168.1.70:554/live#backchannel=0", "ffmpeg:garage#audio=aac"]}}}
    """.trimIndent()

    private val import = FrigateCameraImport(config, "10.0.0.5") {}

    @Test
    fun offersCamerasThenUnusedStreams() {
        assertEquals(listOf("camera:back_garden", "camera:driveway", "camera:front_door", "stream:garage"), import.offers.map { it.id })
        val front = import.offers.first { it.id == "camera:front_door" }
        assertEquals("rtsp://10.0.0.5:8654/cam264", front.relayUrl)
        assertEquals("rtsp://192.168.1.64:554/Streaming/Channels/101", front.directUrl)
        assertTrue(front.directNeedsLogin)
        assertEquals("rtsp://10.0.0.5:8654/cam264_sub", front.subRelayUrl)
        assertEquals("rtsp://192.168.1.64:554/Streaming/Channels/102", front.subDirectUrl)
        val driveway = import.offers.first { it.id == "camera:driveway" }
        assertEquals("rtsp://10.0.0.5:8654/cam265", driveway.relayUrl)
        assertEquals("rtsp://192.168.1.65:554/h265", driveway.directUrl)
        assertEquals("", driveway.subRelayUrl)
        val garden = import.offers.first { it.id == "camera:back_garden" }
        assertEquals("", garden.relayUrl)
        assertEquals("rtsp://192.168.1.80:554/sub", garden.subDirectUrl)
        assertEquals("rtsp://10.0.0.5:8654/garage", import.offers.first { it.id == "stream:garage" }.relayUrl)
        assertEquals(RtspLogin("relay", "relay pass"), import.relayLogin)
    }

    @Test
    fun relaysGetFrigatesLoginAndMaskedDirectsAreLeftOut() {
        val plan = import.plan(import.offers.first { it.id == "camera:front_door" }, emptyList(), null, null)
        val result = plan.result!!
        assertEquals("rtsp://relay:relay%20pass@10.0.0.5:8654/cam264", result.relayUrl)
        assertEquals("", result.directUrl)
        assertEquals(2, plan.leftOut)
        assertNull(import.plan(import.offers.first { it.id == "camera:back_garden" }, emptyList(), null, null).result)
    }

    @Test
    fun aCameraHereGivesItsLoginAndIsUpdatedInPlace() {
        val here = Camera.withAddresses(id = "mine", name = "Entrée", url = "rtsp://admin:pw@192.168.1.64:554/Streaming/Channels/101")
        val offer = import.offers.first { it.id == "camera:front_door" }
        val plan = import.plan(offer, listOf(here), null, null)
        assertEquals(here, plan.existing)
        val result = plan.result!!
        assertEquals("mine", result.id)
        assertEquals("Entrée", result.name)
        assertEquals("rtsp://admin:pw@192.168.1.64:554/Streaming/Channels/101", result.directUrl)
        assertEquals("rtsp://admin:pw@192.168.1.64:554/Streaming/Channels/102", result.subDirectUrl)
        assertEquals(0, plan.leftOut)
        val (list, added, updated) = import.apply(listOf(offer), listOf(here), null, null)
        assertEquals(listOf(0, 1), listOf(added, updated))
        assertEquals(1, list.size)
        // The relay plays by default, the camera's own address is the fallback
        assertEquals(result.relayUrl, list[0].url)
        assertEquals(result.directUrl, list[0].fallbackUrl)
    }

    @Test
    fun theCameraLoginTypedFillsMaskedDirects() {
        val plan = import.plan(import.offers.first { it.id == "camera:back_garden" }, emptyList(), null, RtspLogin("cam", "p@ss"))
        assertEquals("rtsp://cam:p%40ss@192.168.1.80:554/main", plan.result!!.directUrl)
    }

    @Test
    fun camerasKeepAllFourAddressesInFiles() {
        val camera = Camera(
            id = "c", name = "Front", relayUrl = "rtsp://r@h:8554/a", directUrl = "rtsp://u:p@cam:554/1",
            subRelayUrl = "rtsp://r@h:8554/a_sub", subDirectUrl = "rtsp://u:p@cam:554/2", useRelay = false, subUseRelay = true,
        )
        assertEquals(listOf(camera), camerasFromJson(camerasToJson(listOf(camera))))
        // An older file, or an older TV's: one address per stream, filed by its port
        val old = camerasFromJson("""[{"id":"o","name":"Old","url":"rtsp://h:8554/a","sub":"rtsp://cam/2"}]""").single()
        assertEquals("rtsp://h:8554/a", old.relayUrl)
        assertEquals("rtsp://cam/2", old.subDirectUrl)
        assertEquals("rtsp://h:8554/a", old.url)
        assertEquals("rtsp://cam/2", old.substreamUrl)
    }
}
