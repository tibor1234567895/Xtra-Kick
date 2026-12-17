package com.xtrakick.app.util

import android.app.Application
import android.content.res.Resources
import android.view.InflateException
import com.xtrakick.app.R
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CrashDiagnosticsTest {
    @Test
    fun pieInflationReportsOnlyLineAndCompiledResource() {
        val id = R.drawable.tv_control_focus.toString(16)
        val cause = Resources.NotFoundException("File /data/private from drawable resource ID #0x$id")
        val error = InflateException("Binary XML file line #42: secret", cause)
        val report = CrashReports.report(error, "1", 1, 28, resources = RuntimeEnvironment.getApplication().resources)
        val messages = report.getValue("exceptions").jsonArray.map { it.jsonObject["message"]?.jsonPrimitive?.content }
        assertEquals(listOf("xmlLine=42", "resource=0x$id drawable/tv_control_focus"), messages)
        assertFalse(report.toString().contains("private"))
        assertFalse(report.toString().contains("secret"))
    }

    @Test
    fun heapReportNeverForwardsRawErrorText() {
        val error = OutOfMemoryError("Failed to allocate a 128 byte allocation with secret text")
        val report = CrashReports.report(error, "1", 1, 36)
        val message = report.getValue("exceptions").jsonArray.first().jsonObject.getValue("message").jsonPrimitive.content
        assertTrue(message.contains("requestBytes=128"))
        assertTrue(message.contains("heapBytes="))
        assertTrue(message.contains("maxBytes="))
        assertFalse(report.toString().contains("secret"))
    }

    @Test
    fun xmlPullParserAndNonAllowlistedResourcesStaySanitized() {
        val stringId = R.string.app_name.toString(16)
        val nonAllowlisted = Resources.NotFoundException("String resource ID #0x$stringId private")
        val unknownPackage = Resources.NotFoundException("Resource ID #0x20123456 private")
        val parser = object : org.xmlpull.v1.XmlPullParserException("secret") {
            override fun getLineNumber(): Int = 88
        }
        val resources = RuntimeEnvironment.getApplication().resources
        val msg1 = CrashReports.report(nonAllowlisted, "1", 1, 28, resources = resources)
            .getValue("exceptions").jsonArray.first().jsonObject["message"]?.jsonPrimitive?.content
        val msg2 = CrashReports.report(unknownPackage, "1", 1, 28, resources = resources)
            .getValue("exceptions").jsonArray.first().jsonObject["message"]?.jsonPrimitive?.content
        val msg3 = CrashReports.report(parser, "1", 1, 28, resources = resources)
            .getValue("exceptions").jsonArray.first().jsonObject["message"]?.jsonPrimitive?.content
        assertEquals("resource=0x$stringId", msg1)
        assertEquals(null, msg2)
        assertEquals("xmlLine=88", msg3)
    }
}
