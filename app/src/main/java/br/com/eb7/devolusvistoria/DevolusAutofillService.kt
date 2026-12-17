package br.com.eb7.devolusvistoria

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray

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
        saveAccessibilityDump(root)
        if (handleReorderDialog(root, prefs)) return
        if (ensureMainListOrder(root, prefs)) return
        if (!prefs.getBoolean("pending", false)) return

        val queue = try { JSONArray(prefs.getString("items_json", "[]").orEmpty()) } catch (_: Exception) { JSONArray() }
        val itemIndex = prefs.getInt("item_index", 0).coerceAtLeast(0)
        val queuedItem = if (queue.length() > itemIndex) queue.optJSONObject(itemIndex) else null
        val item = queuedItem?.optString("item").orEmpty().ifBlank { prefs.getString("item", "").orEmpty() }
        val material = queuedItem?.optString("material").orEmpty().ifBlank { prefs.getString("material", "").orEmpty() }
        val color = queuedItem?.optString("cor").orEmpty().ifBlank { prefs.getString("cor", "").orEmpty() }
        val state = queuedItem?.optString("estado").orEmpty().ifBlank { prefs.getString("estado", "").orEmpty() }
        // O menu do Spinner pode virar a janela ativa; tratar a opção antes de procurar o formulário.
        if (prefs.getString("stage", "").orEmpty() == "selecting_state") {
            val option = findStateOption(root, state)
            if (option != null && option.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                prefs.edit().putBoolean("state_selected", true).putString("stage", "state_selected").apply()
                return
            }

            // Se a janela ativa ainda é o formulário, o menu nem chegou a abrir.
            // Nesse caso, clicar novamente no Spinner (e não rolar o formulário).
            val spinnerInForm = findById(root, "com.devolus.vistoria2:id/s_estado")
            if (spinnerInForm != null) {
                spinnerInForm.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return
            }

            // Se o menu estiver aberto, rola a própria lista de opções.
            val moved = scrollStateList(root)
            if (!moved) {
                // Alguns Spinners expõem a lista sem marcar isScrollable.
                val list = findListView(root)
                list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            return
        }

        val stageBeforeForm = prefs.getString("stage", "").orEmpty()
        val itemField = findById(root, "com.devolus.vistoria2:id/actv_item")
        val materialField = findById(root, "com.devolus.vistoria2:id/actv_material")
        val colorField = findById(root, "com.devolus.vistoria2:id/actv_cor")
        val stateSpinner = findById(root, "com.devolus.vistoria2:id/s_estado")
        val formVisible = itemField != null && materialField != null && stateSpinner != null

        if (formVisible && stageBeforeForm == "next_item") {
            prefs.edit().putString("stage", "filling_form").putBoolean("state_selected", false).apply()
        }

        if (!formVisible) {
            val stage = prefs.getString("stage", "").orEmpty()
            val now = System.currentTimeMillis()
            if (stage == "waiting_form" && now - prefs.getLong("last_action_ms", 0L) < 2500L) return
            val add = findById(root, "com.devolus.vistoria2:id/fab_add")
            if (add?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                prefs.edit().putString("stage", "waiting_form").putLong("last_action_ms", now).apply()
            } else {
                prefs.edit().putString("stage", "add_button_not_found").apply()
            }
            return
        }

        // Campos exatos identificados no diagnóstico enviado pelo usuário.
        var filled = 0
        if (item.isNotBlank() && itemField != null && setText(itemField, item)) filled++
        if (material.isNotBlank() && materialField != null && setText(materialField, material)) filled++
        if (color.isNotBlank() && colorField != null && setText(colorField, color)) filled++
        prefs.edit().putInt("last_filled", filled).putString("stage", "filling_form").apply()

        // Estado é uma lista suspensa (Spinner), não um campo de texto.
        val currentStage = prefs.getString("stage", "").orEmpty()
        val stateDone = prefs.getBoolean("state_selected", false)
        if (!stateDone) {
            val option = findStateOption(root, state)
            if (option != null && option.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                prefs.edit().putBoolean("state_selected", true).putString("stage", "state_selected").apply()
                return
            }
            stateSpinner?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            prefs.edit().putString("stage", "selecting_state").apply()
            return
        }

        // Só confirma e fecha o cadastro depois de preencher os três campos e selecionar o estado.
        if (filled == 3) {
            val ok = findById(root, "android:id/button1")
            if (ok?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                val nextIndex = itemIndex + 1
                if (queue.length() > nextIndex) {
                    prefs.edit().putInt("item_index", nextIndex)
                        .putString("stage", "next_item")
                        .putBoolean("state_selected", false)
                        .putInt("last_filled", 0)
                        .putLong("last_action_ms", System.currentTimeMillis())
                        .apply()
                } else {
                    prefs.edit().putBoolean("pending", false).putString("stage", "completed")
                        .putInt("last_filled", 4).putBoolean("state_selected", false)
                        .putInt("item_index", queue.length()).apply()
                }
            } else {
                prefs.edit().putString("stage", "ready_to_confirm").apply()
            }
        }
    }

    private fun ensureMainListOrder(root: AccessibilityNodeInfo, prefs: android.content.SharedPreferences): Boolean {
        // Na tela principal, confere a lista e abre o menu de reordenação sozinho
        // somente quando a ordem desejada ainda não foi alcançada.
        val list = findById(root, "com.devolus.vistoria2:id/list") ?: return false
        val reorderButton = findById(root, "com.devolus.vistoria2:id/action_reordenar") ?: return false

        fun normalize(value: String): String =
            java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{Mn}+"), "").lowercase(java.util.Locale.ROOT)

        fun rank(description: String): Int {
            val value = normalize(description)
            return when {
                value == "porta" || value == "batente" || value.startsWith("batente ") ||
                    value.startsWith("porta de ") || value.startsWith("porta em ") -> 0
                value.contains("piso") -> 1
                value.contains("rodape") -> 2
                value.contains("parede") -> 3
                value.contains("teto") || value.contains("forro") -> 4
                else -> 5
            }
        }

        val descriptions = mutableListOf<String>()
        fun collect(node: AccessibilityNodeInfo) {
            val id = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
            if (id == "com.devolus.vistoria2:id/tv_descricao") {
                node.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { descriptions.add(it) }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collect(child)
            }
        }
        collect(list)
        if (descriptions.size < 2) {
            prefs.edit().putLong("last_reorder_open_ms", 0L).apply()
            return false
        }

        val desired = descriptions.withIndex()
            .sortedWith(compareBy<IndexedValue<String>> { rank(it.value) }.thenBy { it.index })
            .map { it.value }
        if (descriptions == desired) {
            prefs.edit().putLong("last_reorder_open_ms", 0L).apply()
            return false
        }

        val now = System.currentTimeMillis()
        val lastOpen = prefs.getLong("last_reorder_open_ms", 0L)
        if (now - lastOpen < 4000L) return true

        if (reorderButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            prefs.edit().putBoolean("reorder_auto_mode", true)
                .putLong("last_reorder_open_ms", now)
                .putString("stage", "reorder_auto_opened").apply()
            return true
        }
        return false
    }

    private fun handleReorderDialog(root: AccessibilityNodeInfo, prefs: android.content.SharedPreferences): Boolean {
        val recycler = findById(root, "com.devolus.vistoria2:id/recyclerView") ?: return false
        // Se o usuário abriu as três barrinhas manualmente, não interferir:
        // mantém o diálogo aberto para que ele possa arrastar os itens.
        // A automação só atua quando o próprio EB7 abriu o diálogo.
        if (!prefs.getBoolean("reorder_auto_mode", false)) return true
        if (prefs.getBoolean("reorder_gesture_running", false)) return true

        data class Row(val description: String, val bounds: Rect, val rank: Int)
        fun normalize(value: String): String = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "").lowercase(java.util.Locale.ROOT)
        fun rank(description: String): Int {
            val value = normalize(description)
            return when {
                value == "porta" || value == "batente" || value.startsWith("batente ") ||
                    value.startsWith("porta de ") || value.startsWith("porta em ") -> 0
                value.contains("piso") -> 1
                value.contains("rodape") -> 2
                value.contains("parede") -> 3
                value.contains("teto") || value.contains("forro") -> 4
                else -> 5
            }
        }

        val rows = mutableListOf<Row>()
        fun collect(node: AccessibilityNodeInfo) {
            val id = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
            val description = node.text?.toString()?.trim().orEmpty()
            if (id == "com.devolus.vistoria2:id/text" && description.isNotBlank()) {
                val bounds = Rect()
                val parent = try { node.parent } catch (_: Exception) { null }
                val parentId = try { parent?.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
                if (parent != null && parentId == "com.devolus.vistoria2:id/rl_simple_list") {
                    parent.getBoundsInScreen(bounds)
                } else {
                    node.getBoundsInScreen(bounds)
                }
                rows.add(Row(description, bounds, rank(description)))
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collect(child)
            }
        }
        collect(recycler)
        if (rows.size < 2) return true

        // Recalcula toda a lista atual sempre que o diálogo abre: uma porta
        // cadastrada numa foto posterior sobe para o primeiro lugar.
        val desired = rows.withIndex()
            .sortedWith(compareBy<IndexedValue<Row>> { it.value.rank }.thenBy { it.index })
            .map { it.value }
        val mismatch = rows.indices.firstOrNull { rows[it].description != desired[it].description }
        if (mismatch == null) {
            findById(root, "android:id/button1")?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            prefs.edit().putBoolean("reorder_gesture_running", false)
                .putBoolean("reorder_auto_mode", false)
                .putString("stage", "reordered").apply()
            return true
        }

        val wantedRow = desired[mismatch]
        val sourceIndex = rows.indexOfFirst { it === wantedRow }
        if (sourceIndex < 0) return true
        val source = rows[sourceIndex]
        val target = rows[mismatch]
        if (source.bounds.isEmpty || target.bounds.isEmpty) return true

        val recyclerBounds = Rect()
        recycler.getBoundsInScreen(recyclerBounds)
        val inset = 18
        fun safeX(rect: Rect): Float =
            rect.centerX().coerceIn(recyclerBounds.left + inset, recyclerBounds.right - inset).toFloat()
        fun safeY(rect: Rect): Float =
            rect.centerY().coerceIn(recyclerBounds.top + inset, recyclerBounds.bottom - inset).toFloat()

        val startX = safeX(source.bounds)
        val startY = safeY(source.bounds)
        val destinationX = safeX(target.bounds)
        val destinationEdge = if (sourceIndex > mismatch) {
            target.bounds.top + (target.bounds.height() * 0.20f).toInt()
        } else {
            target.bounds.bottom - (target.bounds.height() * 0.20f).toInt()
        }
        val destinationY = destinationEdge.coerceIn(
            recyclerBounds.top + inset, recyclerBounds.bottom - inset
        ).toFloat()

        // Um único dispatch: o Android cancela um gesto anterior quando recebe
        // outro dispatchGesture, o que interrompia a continuação do arraste.
        // Pequenos movimentos de 1 px ficam abaixo do touch-slop e simulam a
        // espera do toque longo antes de levar o mesmo dedo até o destino.
        val dragPath = android.graphics.Path().apply {
            moveTo(startX, startY)
            // Mantém o dedo praticamente parado antes de arrastar.
            // O comprimento acumulado desse micro movimento reserva a maior
            // parte do gesto para o toque longo, sem ultrapassar 1 px de desvio.
            for (i in 0 until 180) {
                lineTo(if (i % 2 == 0) startX + 1f else startX, startY)
            }
            lineTo(startX, (startY + destinationY) / 2f)
            lineTo(destinationX, destinationY)
        }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(
            dragPath, 0, 3000, false
        )
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        prefs.edit().putBoolean("reorder_gesture_running", true)
            .putString("stage", "reorder_single_gesture")
            .putString("reorder_coordinates",
                "${startX.toInt()},${startY.toInt()}->${destinationX.toInt()},${destinationY.toInt()}")
            .apply()

        if (rootInActiveWindow?.packageName?.toString() != "com.devolus.vistoria2") {
            prefs.edit().putBoolean("reorder_gesture_running", false)
                .putString("stage", "reorder_window_lost_before_gesture").apply()
            return true
        }

        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    val freshRoot = rootInActiveWindow
                    if (freshRoot?.packageName?.toString() == "com.devolus.vistoria2") {
                        prefs.edit().putBoolean("reorder_gesture_running", false).apply()
                        handleReorderDialog(freshRoot, prefs)
                    } else {
                        prefs.edit().putBoolean("reorder_gesture_running", false)
                            .putString("stage", "reorder_window_lost_after_gesture").apply()
                    }
                }, 650)
            }

            override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) {
                prefs.edit().putBoolean("reorder_gesture_running", false)
                    .putString("stage", "reorder_single_gesture_cancelled").apply()
            }
        }, null)

        if (!dispatched) {
            prefs.edit().putBoolean("reorder_gesture_running", false)
                .putString("stage", "reorder_single_gesture_dispatch_failed").apply()
        }
        return true
    }

    private fun findById(root: AccessibilityNodeInfo, wanted: String): AccessibilityNodeInfo? {
        val id = try { root.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
        if (id == wanted) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findById(child, wanted)
            if (found != null) return found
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

    private fun scrollStateList(root: AccessibilityNodeInfo): Boolean {
        fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isScrollable) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = findScrollable(child)
                if (found != null) return found
            }
            return null
        }
        val list = findScrollable(root) ?: root
        return list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    private fun findListView(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (root.className?.toString() == "android.widget.ListView") return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findListView(child)
            if (found != null) return found
        }
        return null
    }

    private fun findStateOption(root: AccessibilityNodeInfo, state: String): AccessibilityNodeInfo? {
        // Correspondência exata: evita selecionar "Bom estado, funcionando, sem vazamento".
        val wanted = when {
            state.contains("funcionando", true) -> "bom estado funcionando"
            state.contains("regular", true) -> "estado regular"
            state.contains("mau", true) || state.contains("ruim", true) -> "mau estado"
            state.contains("bom", true) -> "bom estado"
            else -> state.trim()
        }
        fun normalize(value: String): String {
            return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{Mn}+"), "")
                .lowercase(java.util.Locale.ROOT)
                .replace(Regex("[^a-z0-9]"), "")
                .removePrefix("em")
        }
        val target = normalize(wanted)
        fun walk(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val candidates = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            if (node.isClickable && candidates.any { normalize(it) == target }) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = walk(child)
                if (found != null) return found
            }
            return null
        }
        return walk(root)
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
            output.append("  ".repeat(depth.coerceAtMost(8))).append("[").append(count).append("] ")
                .append("class=").append(node.className?.toString().orEmpty())
                .append(" text=").append(text.take(180)).append(" desc=").append(desc.take(120))
                .append(" hint=").append(hint.take(120)).append(" id=").append(viewId)
                .append(" clickable=").append(node.isClickable).append(" longClickable=").append(node.isLongClickable).append(" scrollable=").append(node.isScrollable).append(" editable=").append(node.isEditable)
                .append(" bounds=").append(rect.flattenToString()).append("\n")
            for (i in 0 until node.childCount) {
                if (count >= 180 || output.length >= 18000) break
                val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        // Captura SOMENTE a lista principal do ambiente. O diálogo Reordenar usa
        // id/text e não pode substituir a lista real; telas de formulário também
        // não podem apagar o último snapshot válido.
        val descriptions = JSONArray()
        fun collectDescriptions(node: AccessibilityNodeInfo) {
            val nodeId = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
            if (nodeId == "com.devolus.vistoria2:id/tv_descricao") {
                val value = node.text?.toString()?.trim().orEmpty()
                if (value.isNotBlank() && !((0 until descriptions.length()).any { descriptions.optString(it) == value })) {
                    descriptions.put(value)
                }
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                collectDescriptions(child)
            }
        }
        collectDescriptions(root)
        val prefs = getSharedPreferences("eb7_autofill", MODE_PRIVATE)
        val edit = prefs.edit().putString("accessibility_dump", output.toString())

        // Só uma tela que contém simultaneamente a lista do ambiente e o botão
        // Reordenar confirma que estamos na lista principal (não em formulário,
        // diálogo ou outra tela do Devolus). Nessa tela, salvar também [] é essencial:
        // significa que o usuário apagou todos os itens do ambiente.
        val isMainEnvironmentList =
            findById(root, "com.devolus.vistoria2:id/list") != null &&
            findById(root, "com.devolus.vistoria2:id/action_reordenar") != null

        if (isMainEnvironmentList) {
            val now = System.currentTimeMillis()
            edit.putString("existing_descriptions", descriptions.toString())
                .putString("existing_descriptions_source", "main_environment_list")
                .putLong("existing_descriptions_timestamp", now)
                .putLong("dump_timestamp", now)
                .putString("dump_package", "com.devolus.vistoria2")
        }
        edit.apply()
    }

    override fun onInterrupt() {
        getSharedPreferences("eb7_autofill", MODE_PRIVATE).edit().putBoolean("service_connected", false).apply()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        getSharedPreferences("eb7_autofill", MODE_PRIVATE).edit().putBoolean("service_connected", false).apply()
        return super.onUnbind(intent)
    }
}
