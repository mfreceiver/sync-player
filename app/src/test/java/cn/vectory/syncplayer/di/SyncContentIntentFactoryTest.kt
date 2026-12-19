package cn.vectory.syncplayer.di

import android.content.ComponentName
import android.content.Intent
import cn.vectory.syncplayer.MainActivity
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.sync.ACTION_NAVIGATE_SYNC
import cn.vectory.syncplayer.sync.EXTRA_SYNC_RELATION_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncContentIntentFactoryTest {

    private val factory = SyncModule.provideSyncContentIntentFactory()

    @Test
    fun contentIntentOpensTheSyncPreviewOfTheGivenRelation() {
        val context = RuntimeEnvironment.getApplication()

        val intent = shadowOf(factory.forRelation(context, 42L)).savedIntent

        assertEquals(ComponentName(context, MainActivity::class.java), intent.component)
        assertEquals(ACTION_NAVIGATE_SYNC, intent.action)
        assertEquals(setOf("navigateTo", EXTRA_SYNC_RELATION_ID), intent.extras?.keySet())
        assertEquals("syncPreview", intent.getStringExtra("navigateTo"))
        assertEquals(42L, intent.getLongExtra(EXTRA_SYNC_RELATION_ID, 0L))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
    }

    @Test
    fun contentIntentIsDeterminedByItsArgumentsAlone() {
        val context = RuntimeEnvironment.getApplication()

        assertEquals(factory.forRelation(context, 42L), factory.forRelation(context, 42L))
        assertNotEquals(factory.forRelation(context, 42L), factory.forRelation(context, 43L))
    }
}
