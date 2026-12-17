package br.com.eb7.devolusvistoria

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class DevolusAutofillService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName?.toString() != "com.devolus.vistoria2") return
        val prefs = getSharedPreferences("eb7_autofill", MODE_PRIVATE)
        if (!prefs.getBoolean("pending", false)) return
        val root = rootInActiveWindow ?: return

        val targets = listOf(
            Target("item", listOf("item", "descrição do item", "descrição")),
            Target("material", listOf("material")),
            Target("cor", listOf("cor")),
            Target("estado", listOf("estado", "condição"))
        )

        var filled = 0
        for (target in targets) {
            val value = prefs.getString(target.key, "").orEmpty()
            if (value.isBlank()) continue

            val label = findLabel(root, target.labels) ?: continue
            // Só preenche um campo editável associado ao próprio rótulo.
            // Não procura campos seguintes na tela: isso evita escrever Estado em Complemento.
            val editable = findEditableInSameField(label)
            if (editable != null && setText(editable, value)) filled++
        }

        prefs.edit().putInt("last_filled", filled).apply()
        if (filled == targets.count { prefs.getString(it.key, "").orEmpty().isNotBlank() }) {
            prefs.edit().putBoolean("pending", false).apply()
        }
    }

    private data class Target(val key: String, val labels: List<String>)

    private fun nodeLabel(node: AccessibilityNodeInfo): String {
        return (node.text?.toString() ?: node.contentDescription?.toString()
            ?: node.hintText?.toString() ?: "").trim().lowercase()
    }

    private fun findLabel(root: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        if (labels.any { nodeLabel(root) == it || nodeLabel(root).startsWith("$it:") }) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findLabel(child, labels)
            if (found != null) return found
        }
        return null
    }

    private fun findEditableInSameField(label: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (label.isEditable) return label
        val parent = label.parent ?: return null
        // Campo só é considerado associado quando o rótulo e o editor compartilham
        // o mesmo contêiner imediato. Sem associação clara, não arrisca preencher.
        var editable: AccessibilityNodeInfo? = null
        for (i in 0 until parent.childCount) {
            val child = parent.getChild(i) ?: continue
            if (child.isEditable) {
                if (editable != null) return null
                editable = child
            }
            val nested = findEditable(child)
            if (nested != null) {
                if (editable != null) return null
                editable = nested
            }
        }
        return editable
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        var found: AccessibilityNodeInfo? = null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val candidate = findEditable(child) ?: continue
            if (found != null) return null
            found = candidate
        }
        return found
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean {
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) { false }
    }

    override fun onInterrupt() {}
}
