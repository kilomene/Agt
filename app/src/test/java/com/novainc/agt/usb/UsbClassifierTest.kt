package com.novainc.agt.usb

import org.junit.Assert.assertEquals
import org.junit.Test

class UsbClassifierTest {

    private fun facts(
        vendor: Int = 0x1234,
        deviceClass: Int = 0,
        interfaces: List<Pair<Int, Pair<Int, Int>>> = emptyList()
    ): UsbClassFacts {
        return UsbClassFacts(
            vendorId = vendor,
            productId = 0x5678,
            deviceClass = deviceClass,
            deviceSubclass = 0,
            deviceProtocol = 0,
            interfaces = interfaces.map { (cls, subProto) ->
                UsbClassFacts.InterfaceFacts(cls, subProto.first, subProto.second)
            }
        )
    }

    @Test
    fun storageDriveByInterface() {
        val kind = UsbClassifier.classify(
            facts(interfaces = listOf(8 to (6 to 80)))
        )
        assertEquals(UsbDeviceKind.Storage, kind)
    }

    @Test
    fun storageDriveByDeviceClass() {
        assertEquals(
            UsbDeviceKind.Storage,
            UsbClassifier.classify(facts(deviceClass = 8))
        )
    }

    @Test
    fun keyboardAndMouseByHidProtocol() {
        assertEquals(
            UsbDeviceKind.Keyboard,
            UsbClassifier.classify(facts(interfaces = listOf(3 to (1 to 1))))
        )
        assertEquals(
            UsbDeviceKind.Mouse,
            UsbClassifier.classify(facts(interfaces = listOf(3 to (1 to 2))))
        )
    }

    @Test
    fun hubByDeviceClassWins() {
        assertEquals(
            UsbDeviceKind.Hub,
            UsbClassifier.classify(
                facts(deviceClass = 9, interfaces = listOf(8 to (6 to 80)))
            )
        )
    }

    @Test
    fun phoneByDebugInterface() {
        val kind = UsbClassifier.classify(
            facts(
                interfaces = listOf(
                    6 to (1 to 1),
                    255 to (66 to 1)
                )
            )
        )
        assertEquals(UsbDeviceKind.Phone, kind)
    }

    @Test
    fun phoneByAppleVendor() {
        assertEquals(
            UsbDeviceKind.Phone,
            UsbClassifier.classify(
                facts(vendor = 0x05ac, interfaces = listOf(255 to (0 to 0)))
            )
        )
    }

    @Test
    fun cameraByStillImageAndVideo() {
        assertEquals(
            UsbDeviceKind.Camera,
            UsbClassifier.classify(facts(interfaces = listOf(6 to (1 to 1))))
        )
        assertEquals(
            UsbDeviceKind.Camera,
            UsbClassifier.classify(facts(interfaces = listOf(14 to (1 to 0))))
        )
    }

    @Test
    fun audioByInterface() {
        assertEquals(
            UsbDeviceKind.Audio,
            UsbClassifier.classify(
                facts(interfaces = listOf(1 to (1 to 0), 1 to (2 to 0)))
            )
        )
    }

    @Test
    fun networkByEthernetModelAndRndis() {
        assertEquals(
            UsbDeviceKind.Network,
            UsbClassifier.classify(facts(interfaces = listOf(2 to (6 to 0))))
        )
        assertEquals(
            UsbDeviceKind.Network,
            UsbClassifier.classify(facts(interfaces = listOf(239 to (2 to 1))))
        )
    }

    @Test
    fun serialByAcmAndKnownVendor() {
        assertEquals(
            UsbDeviceKind.Serial,
            UsbClassifier.classify(facts(interfaces = listOf(2 to (2 to 1))))
        )
        assertEquals(
            UsbDeviceKind.Serial,
            UsbClassifier.classify(
                facts(vendor = 0x1a86, interfaces = listOf(255 to (0 to 0)))
            )
        )
    }

    @Test
    fun printerByInterface() {
        assertEquals(
            UsbDeviceKind.Printer,
            UsbClassifier.classify(facts(interfaces = listOf(7 to (1 to 2))))
        )
    }

    @Test
    fun compositePrefersStorageOverHid() {
        val kind = UsbClassifier.classify(
            facts(interfaces = listOf(3 to (1 to 1), 8 to (6 to 80)))
        )
        assertEquals(UsbDeviceKind.Storage, kind)
    }

    @Test
    fun unknownWhenNothingSpeaks() {
        assertEquals(
            UsbDeviceKind.Unknown,
            UsbClassifier.classify(facts(interfaces = listOf(11 to (0 to 0))))
        )
        assertEquals(
            UsbDeviceKind.Unknown,
            UsbClassifier.classify(facts())
        )
    }

    @Test
    fun permissionStatesFoldHonestly() {
        assertEquals(
            UsbPermissionState.Granted,
            resolvePermissionState(
                platformGranted = true,
                rememberedGrant = false,
                rememberedDenial = true,
                askedThisSession = true
            )
        )
        assertEquals(
            UsbPermissionState.Denied,
            resolvePermissionState(
                platformGranted = false,
                rememberedGrant = true,
                rememberedDenial = true,
                askedThisSession = false
            )
        )
        assertEquals(
            UsbPermissionState.NotRequested,
            resolvePermissionState(
                platformGranted = false,
                rememberedGrant = true,
                rememberedDenial = false,
                askedThisSession = false
            )
        )
        assertEquals(
            UsbPermissionState.NotRequested,
            resolvePermissionState(
                platformGranted = false,
                rememberedGrant = false,
                rememberedDenial = false,
                askedThisSession = false
            )
        )
    }

    @Test
    fun hexTextIsStable() {
        assertEquals("0x05ac", hex4(0x05ac))
        assertEquals("0x0000", hex4(0))
        assertEquals("0xffff", hex4(0x1ffff))
    }
}
