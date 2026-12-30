package com.eidric.imagetopdf

import android.content.res.Configuration
import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Build
import android.os.LocaleList
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class BrandingInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun applicationLabelFollowsSystemLanguage() {
        val label = context.applicationInfo.labelRes
        assertEquals(R.string.app_name, label)
        val names = mapOf(
            "zh-CN" to "图转", "zh-SG" to "图转", "zh-Hans" to "图转",
            "zh-TW" to "圖轉", "zh-HK" to "圖轉", "zh-Hant" to "圖轉",
            "en-US" to "PictLeaf", "en-GB" to "PictLeaf", "fr-FR" to "PictLeaf",
        )
        for ((tag, expected) in names) {
            val config = Configuration().apply { setLocales(LocaleList.forLanguageTags(tag)) }
            assertEquals(tag, expected, context.createConfigurationContext(config).getString(label))
        }
    }

    @Test
    fun launcherIconsProvideAdaptiveLayers() {
        for (id in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val icon = context.getDrawable(id) as AdaptiveIconDrawable
            assertNotNull(icon.background)
            assertNotNull(icon.foreground)
            if (Build.VERSION.SDK_INT >= 33) assertNotNull(icon.monochrome)
        }
    }
}
