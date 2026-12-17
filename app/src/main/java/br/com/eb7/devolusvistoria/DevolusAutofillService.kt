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

        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collect(root, nodes)
        val targets = mapOf(
            "item" to listOf("item", "descrição do item", "descrição"),
            "material" to listOf("material"),
            "cor" to listOf("cor"),
            "estado" to listOf("estado", "condição")
        )
        var filled = 0
        for ((key, labels) in targets) {
            val value = prefs.getString(key, "").orEmpty()
            if (value.isBlank()) continue
            val labelIndex = nodes.indexOfFirst { node ->
                val label = (node.text?.toString() ?: node.contentDescription?.toString() ?: "")
                    .trim().lowercase()
                labels.any { label == it || label.startsWith("$it:") || label.startsWith("$it ") }
            }
            if (labelIndex < 0) continue
            val candidate = findEditableNear(nodes, labelIndex)
            if (candidate != null && setText(candidate, value)) filled++
        }
        if (filled >= 3) {
            prefs.edit().putBoolean("pending", false).putInt("last_filled", filled).apply()
        }
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collect(child, out)
        }
    }

    private fun findEditableNear(nodes: List<AccessibilityNodeInfo>, labelIndex: Int): AccessibilityNodeInfo? {
        val label = nodes[labelIndex]
        var parent = label.parent
        var depth = 0
        while (parent != null && depth < 4) {
            val found = findEditable(parent)
            if (found != null) return found
            parent = parent.parent
            depth++
        }
        for (i in labelIndex + 1 until minOf(nodes.size, labelIndex + 7)) {
            if (nodes[i].isEditable) return nodes[i]
            val text = (nodes[i].text?.toString() ?: "").trim()
            if (text.isNotEmpty() && !nodes[i].isEditable) break
        }
        return null
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findEditable(child)
            if (result != null) return result
        }
        return null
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
