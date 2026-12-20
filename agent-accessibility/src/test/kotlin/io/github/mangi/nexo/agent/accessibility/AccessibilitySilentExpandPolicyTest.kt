package io.github.mangi.nexo.agent.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilitySilentExpandPolicyTest {
    private fun eligible(
        text: String = "展开更多", description: String = "", expand: Boolean = true,
        collapse: Boolean = false, self: Boolean = true, checkable: Boolean = false,
        selected: Boolean = false, editable: Boolean = false, password: Boolean = false,
        longClickable: Boolean = false,
    ) = AccessibilitySilentExpandPolicy.eligible(
        text, description, expand, collapse, self, checkable, selected, editable, password, longClickable,
    )

    @Test fun acceptsOnlyExplicitExpandLabels() {
        assertTrue(eligible())
        assertTrue(eligible(text = "", description = "Show More"))
        assertFalse(eligible(text = "发送"))
        assertFalse(eligible(text = "展开", description = "支付"))
        assertFalse(eligible(text = "展开并发送"))
    }

    @Test fun requiresUnexpandedSelfTargetAndExcludesStatefulControls() {
        assertFalse(eligible(expand = false))
        assertFalse(eligible(collapse = true))
        assertFalse(eligible(self = false))
        assertFalse(eligible(checkable = true))
        assertFalse(eligible(selected = true))
        assertFalse(eligible(editable = true))
        assertFalse(eligible(password = true))
        assertFalse(eligible(longClickable = true))
    }
}
