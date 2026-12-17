package br.com.eb7.devolusvistoria

import android.accessibilityservice.AccessibilityService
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
        if (!prefs.getBoolean("pending", false)) return
        val root = rootInActiveWindow ?: return

        // O cadastro já está aberto? Procura os campos antes de tentar tocar no botão de adicionar.
        val itemValue = prefs.getString("item", "").orEmpty()
        val materialValue = prefs.getString("material", "").orEmpty()
        val colorValue = prefs.getString("cor", "").orEmpty()
        val stateValue = prefs.getString("estado", "").orEmpty()

        val formVisible = hasLabel(root, listOf("quantidade")) &&
            (hasLabel(root, listOf("item")) || hasLabel(root, listOf("descrição")))

        if (!formVisible) {
            // Aciona o botão + apenas uma vez. Evita cliques repetidos
            // enquanto o formulário está abrindo ou permanece na tela.
            val stage = prefs.getString("stage", "").orEmpty()
            if (stage == "waiting_form" || stage == "filling_form") return

            val add = findAddButton(root)
            if (add != null && add.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                prefs.edit().putString("stage", "waiting_form").apply()
            }
            return
        }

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

    private fun findAddButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val candidates = listOf("adicionar item", "adicionar", "novo item", "mais", "+")
        val text = labelText(root)
        val viewId = try { root.viewIdResourceName?.lowercase().orEmpty() } catch (_: Exception) { "" }
        val className = root.className?.toString()?.lowercase().orEmpty()
        if (root.isClickable && (candidates.any { text == it || text.contains(it) } ||
                viewId.contains("add") || viewId.contains("plus") || viewId.contains("fab") ||
                (text.isBlank() && (className.contains("imagebutton") || className.contains("floatingactionbutton"))))) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findAddButton(child)
            if (found != null) return found
        }
        // Em algumas versões, o botão + fica no mesmo bloco do título "Itens".
        val itemsLabel = findLabelNode(root, listOf("itens"))
        var parent = itemsLabel?.parent
        repeat(3) {
            if (parent != null) {
                val buttons = mutableListOf<AccessibilityNodeInfo>()
                collectClickable(parent!!, buttons)
                if (buttons.size == 1) return buttons[0]
                parent = parent?.parent
            }
        }
        return null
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
        // Primeiro caso: o próprio editor expõe o rótulo como dica (hint).
        val direct = findEditableByHint(root, labels)
        if (direct != null) return setText(direct, value)

        // Segundo caso: o texto do rótulo e o editor estão dentro do mesmo cartão/campo.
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

        // Campos de seleção podem ser clicáveis em vez de editáveis.
        val clickable = findClickableLabel(root, labels) ?: return false
        if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            // Em seletores com lista aberta, escolhe a opção textual correspondente.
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
