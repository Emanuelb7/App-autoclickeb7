package br.com.eb7.devolusvistoria

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class DevolusAutofillService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        getSharedPreferences("eb7_autofill", MODE_PRIVATE).edit()
            .putBoolean("service_connected", true).apply()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName?.toString() != "com.devolus.vistoria2") return
        val prefs = getSharedPreferences("eb7_autofill", MODE_PRIVATE)
        val root = rootInActiveWindow ?: return

        // Guarda a árvore real da tela para diagnosticar os nomes e tipos dos campos.
        saveAccessibilityDump(root)

        if (!prefs.getBoolean("pending", false)) return

        val itemValue = prefs.getString("item", "").orEmpty()
        val materialValue = prefs.getString("material", "").orEmpty()
        val colorValue = prefs.getString("cor", "").orEmpty()
        val stateValue = prefs.getString("estado", "").orEmpty()

        val formVisible = hasLabel(root, listOf("quantidade")) &&
            (hasLabel(root, listOf("item")) || hasLabel(root, listOf("descrição")))

        if (!formVisible) {
            // A lista continua visível: abre somente o botão "+" normal (não o botão de IA).
            // Se o Devolus não abriu o formulário, tenta novamente após uma pequena espera.
            val stage = prefs.getString("stage", "").orEmpty()
            val lastAction = prefs.getLong("last_action_ms", 0L)
            val now = System.currentTimeMillis()
            if (stage == "waiting_form" && now - lastAction < 2500L) return

            val add = findNormalAddButton(root)
            if (add != null && add.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                prefs.edit()
                    .putString("stage", "waiting_form")
                    .putLong("last_action_ms", now)
                    .apply()
            } else {
                prefs.edit().putString("stage", "add_button_not_found").apply()
            }
            return
        }

        // O formulário foi detectado; limpa o temporizador e tenta preencher em cada evento.
        prefs.edit().putString("stage", "filling_form").putLong("last_action_ms", 0L).apply()

        var filled = 0
        if (itemValue.isNotBlank() && fillField(root, listOf("item", "descrição do item", "descrição"), itemValue)) filled++
        if (materialValue.isNotBlank() && fillField(root, listOf("material"), materialValue)) filled++
        if (colorValue.isNotBlank() && fillField(root, listOf("cor"), colorValue)) filled++
        if (stateValue.isNotBlank() && fillField(root, listOf("estado", "condição"), stateValue)) filled++

        prefs.edit().putInt("last_filled", filled).putString("stage", "filling_form").apply()
        val expected = listOf(itemValue, materialValue, colorValue, stateValue).count { it.isNotBlank() }
        if (expected > 0 && filled == expected) {
            prefs.edit().putBoolean("pending", false).putString("stage", "filled").apply()
        }
    }

    private fun saveAccessibilityDump(root: AccessibilityNodeInfo) {
        val output = StringBuilder()
        var count = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (count >= 180 || output.length >= 18000) return
            count++
            val rect = Rect()
            try { node.getBoundsInScreen(rect) } catch (_: Exception) {}
            val text = node.text?.toString().orEmpty().replace("\n", " ")
            val desc = node.contentDescription?.toString().orEmpty().replace("\n", " ")
            val hint = try { node.hintText?.toString().orEmpty() } catch (_: Exception) { "" }
            val viewId = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
            output.append("  ".repeat(depth.coerceAtMost(8)))
                .append("[").append(count).append("] ")
                .append("class=").append(node.className?.toString().orEmpty())
                .append(" text=").append(text.take(180))
                .append(" desc=").append(desc.take(120))
                .append(" hint=").append(hint.take(120))
                .append(" id=").append(viewId)
                .append(" clickable=").append(node.isClickable)
                .append(" editable=").append(node.isEditable)
                .append(" bounds=").append(rect.flattenToString())
                .append("\n")
            for (i in 0 until node.childCount) {
                if (count >= 180 || output.length >= 18000) break
                val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        getSharedPreferences("eb7_autofill", MODE_PRIVATE).edit()
            .putString("accessibility_dump", output.toString())
            .putLong("dump_timestamp", System.currentTimeMillis())
            .putString("dump_package", "com.devolus.vistoria2")
            .apply()
    }

    private fun labelText(node: AccessibilityNodeInfo): String =
        listOfNotNull(node.text?.toString(), node.contentDescription?.toString(), node.hintText?.toString())
            .joinToString(" ").trim().lowercase()

    private fun hasLabel(root: AccessibilityNodeInfo, labels: List<String>): Boolean {
        if (labels.any { labelText(root).contains(it) }) return true
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            if (hasLabel(child, labels)) return true
        }
        return false
    }

    private fun findNormalAddButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // ID confirmado pelo diagnóstico: fab_add é o "+" comum.
        // Não usar fab_add_ia, pois ele abre outro fluxo do Devolus.
        val wantedId = "com.devolus.vistoria2:id/fab_add"
        fun search(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val id = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
            if (id == wantedId && node.isClickable) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = search(child)
                if (found != null) return found
            }
            return null
        }
        return search(root)
    }

    private fun collectClickable(node: AccessibilityNodeInfo, output: MutableList<AccessibilityNodeInfo>) {
        if (node.isClickable && labelText(node).isBlank()) {
            output.add(node)
            return
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectClickable(child, output)
            if (output.size > 2) return
        }
    }

    private fun fillField(root: AccessibilityNodeInfo, labels: List<String>, value: String): Boolean {
        val direct = findEditableByHint(root, labels)
        if (direct != null) return setText(direct, value)
        val label = findLabelNode(root, labels) ?: return false
        var container = label.parent
        repeat(4) {
            if (container != null) {
                val editors = mutableListOf<AccessibilityNodeInfo>()
                collectEditable(container!!, editors)
                if (editors.size == 1) return setText(editors[0], value)
                container = container?.parent
            }
        }
        val clickable = findClickableLabel(root, labels) ?: return false
        if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            val option = findTextOption(rootInActiveWindow ?: root, value)
            if (option != null) return option.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        return false
    }

    private fun findEditableByHint(node: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        if (node.isEditable && labels.any { (node.hintText?.toString() ?: "").lowercase().contains(it) }) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableByHint(child, labels)
            if (found != null) return found
        }
        return null
    }

    private fun findLabelNode(node: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        val text = labelText(node)
        if (labels.any { text == it || text.startsWith("$it:") || text.startsWith("$it ") }) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findLabelNode(child, labels)
            if (found != null) return found
        }
        return null
    }

    private fun findClickableLabel(node: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        val text = labelText(node)
        if (node.isClickable && labels.any { text == it || text.contains(it) }) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findClickableLabel(child, labels)
            if (found != null) return found
        }
        return null
    }

    private fun findTextOption(node: AccessibilityNodeInfo, value: String): AccessibilityNodeInfo? {
        val wanted = value.trim().lowercase()
        val current = labelText(node)
        if (current == wanted || current.startsWith("$wanted ")) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findTextOption(child, value)
            if (found != null) return found
        }
        return null
    }

    private fun collectEditable(node: AccessibilityNodeInfo, output: MutableList<AccessibilityNodeInfo>) {
        if (node.isEditable) {
            output.add(node)
            return
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectEditable(child, output)
            if (output.size > 1) return
        }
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

    override fun onInterrupt() {
        getSharedPreferences("eb7_autofill", MODE_PRIVATE).edit()
            .putBoolean("service_connected", false).apply()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        getSharedPreferences("eb7_autofill", MODE_PRIVATE).edit()
            .putBoolean("service_connected", false).apply()
        return super.onUnbind(intent)
    }
}
