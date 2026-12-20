package io.github.mangi.nexo.agent.tool

import android.util.Xml
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.StringReader

@RunWith(RobolectricTestRunner::class)
class AppDeepLinkDiscoveryTest {
    @Test
    fun collectsOnlySchemesFromViewFiltersForActivitiesAndAliases() {
        val parser = Xml.newPullParser().apply {
            setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(StringReader("""
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                  <application>
                    <activity android:name=".Main">
                      <intent-filter>
                        <action android:name="android.intent.action.VIEW"/>
                        <data android:scheme="nexo"/>
                        <data android:scheme="nexo"/>
                        <data android:scheme="https"/>
                      </intent-filter>
                      <intent-filter><action android:name="other"/><data android:scheme="ignored"/></intent-filter>
                    </activity>
                    <activity-alias android:name=".Alias">
                      <intent-filter><data android:scheme="alias"/><action android:name="android.intent.action.VIEW"/></intent-filter>
                    </activity-alias>
                    <service android:name=".Service">
                      <intent-filter><action android:name="android.intent.action.VIEW"/><data android:scheme="ignored"/></intent-filter>
                    </service>
                  </application>
                </manifest>
            """.trimIndent()))
        }
        val filters = mutableListOf<Pair<String, List<String>>>()
        AppDeepLinkDiscovery(RuntimeEnvironment.getApplication()).readManifest(parser) { name, schemes ->
            filters.add(name to schemes)
        }
        assertEquals(listOf(".Main" to listOf("nexo", "https"), ".Alias" to listOf("alias")), filters)
    }
}
