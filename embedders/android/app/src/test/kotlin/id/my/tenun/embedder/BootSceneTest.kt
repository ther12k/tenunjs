package id.my.tenun.embedder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The boot marker (TN-204) must mean "the packaged bundle committed a
 * scene". The engine answers "{}" when a process committed nothing, and
 * that answer used to pass as a 2-byte scene.
 */
class BootSceneTest {

    @Test
    fun aCommittedSceneIsARealScene() {
        assertTrue(MainActivity.isCommittedScene("""{"tenun":"display-list","version":1}"""))
        assertTrue(MainActivity.isCommittedScene("""{"tenun":"other-contract"}"""))
    }

    @Test
    fun theEngineNoSceneAnswerAndAnAbsentSceneAreNotScenes() {
        assertFalse(MainActivity.isCommittedScene("{}"))
        assertFalse(MainActivity.isCommittedScene(""))
        assertFalse(MainActivity.isCommittedScene(null))
    }
}
