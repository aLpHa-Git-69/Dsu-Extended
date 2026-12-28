package com.dsu.extended.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DsuPartitionSpecTest {

    @Test
    fun inferPartitionNameDetectsCommonAndPrefixedPartitionImages() {
        assertEquals("vendor", DsuPartitionSpec.inferPartitionName("vendor.img"))
        assertEquals("vendor", DsuPartitionSpec.inferPartitionName("vendor_a.img.xz"))
        assertEquals("vendor", DsuPartitionSpec.inferPartitionName("vendor-20260401.img.gz"))
        assertEquals("vendor_dlkm", DsuPartitionSpec.inferPartitionName("vendor_dlkm.img"))
        assertEquals("system_ext", DsuPartitionSpec.inferPartitionName("system_ext_gsi.img"))
        assertEquals("system_dlkm", DsuPartitionSpec.inferPartitionName("system_dlkm_b.img"))
        assertEquals("product", DsuPartitionSpec.inferPartitionName("product-arm64.img.xz"))
        assertEquals("odm", DsuPartitionSpec.inferPartitionName("odm.img"))
        assertEquals("odm_dlkm", DsuPartitionSpec.inferPartitionName("odm_dlkm.img"))
        assertEquals("system", DsuPartitionSpec.inferPartitionName("lineage-22.0-arm64-bvN.img.xz"))
    }

    @Test
    fun normalizeAndValidatePartitionNames() {
        assertEquals("vendor", DsuPartitionSpec.normalizePartitionName("/vendor_gsi.img.xz"))
        assertEquals("product", DsuPartitionSpec.normalizePartitionName("Product_a.img"))
        assertEquals("mi_ext", DsuPartitionSpec.normalizePartitionName("mi_ext.img"))

        assertTrue(DsuPartitionSpec.isSupportedPartitionName("vendor"))
        assertTrue(DsuPartitionSpec.isSupportedPartitionName("vendor_dlkm"))
        assertTrue(DsuPartitionSpec.isSupportedPartitionName("mi_ext"))

        assertFalse(DsuPartitionSpec.isSupportedPartitionName("boot"))
        assertFalse(DsuPartitionSpec.isSupportedPartitionName("vendor_boot"))
        assertFalse(DsuPartitionSpec.isSupportedPartitionName("init_boot"))
        assertFalse(DsuPartitionSpec.isSupportedPartitionName("dtbo"))
        assertFalse(DsuPartitionSpec.isSupportedPartitionName("vbmeta"))
        assertFalse(DsuPartitionSpec.isSupportedPartitionName("userdata"))
        assertFalse(DsuPartitionSpec.isSupportedPartitionName("super"))
        assertFalse(DsuPartitionSpec.isSupportedPartitionName("bad-name!"))
    }

    @Test
    fun toGsiBackingImageNameAppendsGsiPostfix() {
        assertEquals("vendor_gsi", DsuPartitionSpec.toGsiBackingImageName("vendor.img"))
        assertEquals("vendor_gsi", DsuPartitionSpec.toGsiBackingImageName("vendor"))
        assertEquals("vendor_gsi", DsuPartitionSpec.toGsiBackingImageName("vendor_gsi"))
        assertEquals("product_gsi", DsuPartitionSpec.toGsiBackingImageName("product_a.img"))
        assertTrue(DsuPartitionSpec.isGsiBackingImageName("vendor_gsi"))
        assertFalse(DsuPartitionSpec.isGsiBackingImageName("vendor"))
    }
}
