package br.com.eb7.devolusvistoria

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context.CLIPBOARD_SERVICE
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { InspectionScreen(this) } }
    }
}

@Composable
fun InspectionScreen(context: Context) {
    var photo by remember { mutableStateOf<Uri?>(null) }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    val settingsPrefs = remember { context.getSharedPreferences("eb7_settings", Context.MODE_PRIVATE) }
    var apiKey by remember {
        mutableStateOf(settingsPrefs.getString("gemini_api_key", "").orEmpty())
    }
    var item by remember { mutableStateOf("") }
    var material by remember { mutableStateOf("") }
    var color by remember { mutableStateOf("") }
    var condition by remember { mutableStateOf("") }
    var detectedItems by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var itemsJson by remember { mutableStateOf("[]") }
    var status by remember { mutableStateOf("Selecione uma foto para começar.") }
    var diagnostic by remember { mutableStateOf("ETAPA: aguardando_foto") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        photo = uri
        preview = null
        item = ""
        material = ""
        color = ""
        condition = ""
        detectedItems = emptyList()
        itemsJson = "[]"
        if (uri != null) {
            try {
                preview = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                val bitmap = preview
                diagnostic = if (bitmap != null) "ETAPA: foto_carregada\\nURI: $uri\\nDimensões: ${bitmap.width} x ${bitmap.height}\\nBytes: ${bitmap.byteCount}\\nChave Gemini configurada: ${apiKey.isNotBlank()}" else "ETAPA: foto_nao_decodificada\\nURI: $uri"
                status = if (bitmap != null) "Foto selecionada. Toque em Analisar com IA." else "Foto escolhida, mas não foi possível decodificá-la."
            } catch (e: Exception) {
                diagnostic = "ETAPA: erro_ao_carregar_foto\\nURI: $uri\\nERRO: ${e.javaClass.simpleName}: ${e.message}"
                status = "Não foi possível abrir essa foto."
            }
        }
    }

    fun analyzePhoto() {
        val uri = photo
        if (uri == null) {
            diagnostic = "ETAPA: analise_bloqueada - nenhuma foto selecionada"
            status = "Primeiro escolha uma foto."
            return
        }
        if (apiKey.isBlank()) {
            diagnostic = "ETAPA: analise_bloqueada - chave Gemini vazia"
            status = "Informe sua chave da Gemini API para ativar a IA."
            return
        }
        val autofillPrefs = context.getSharedPreferences("eb7_autofill", Context.MODE_PRIVATE)
        val snapshotAt = autofillPrefs.getLong("dump_timestamp", 0L)
        val snapshotAge = System.currentTimeMillis() - snapshotAt
        val snapshotIsFresh = snapshotAt > 0L && snapshotAge in 0..900000L &&
            autofillPrefs.getString("dump_package", "") == "com.devolus.vistoria2"
        // A ausência de snapshot não pode impedir a análise da foto.
        // Quando a lista atual do Devolus não foi capturada, analisamos normalmente,
        // mas não usamos uma lista antiga de outro ambiente para filtrar itens.
        val snapshotWarning = if (snapshotIsFresh) "" else
            "AVISO: lista atual do Devolus não capturada; verifique possíveis itens repetidos antes de cadastrar."
        val existingDescriptionsRaw = if (snapshotIsFresh)
            autofillPrefs.getString("existing_descriptions", "[]").orEmpty() else "[]"
        val existingCount = try { JSONArray(existingDescriptionsRaw).length() } catch (_: Exception) { 0 }
        busy = true
        diagnostic = "ETAPA: iniciando_analise\\nFoto: selecionada\\nItens existentes: $existingCount\\nModelo: gemini-3.5-flash-lite" + if (snapshotWarning.isNotBlank()) "\\n$snapshotWarning" else ""
        status = "A IA está analisando a foto e comparando com $existingCount item(ns) já cadastrados..."
        scope.launch {
            try {
                val existingDescriptions = try { JSONArray(existingDescriptionsRaw) } catch (_: Exception) { JSONArray() }
                val result = withContext(Dispatchers.IO) { callGemini(context, uri, apiKey.trim(), existingDescriptions) { diagnostic = it } }
                val sourceItems = result.optJSONArray("itens") ?: JSONArray().put(result)
                val normalizedItems = mutableListOf<JSONObject>()
                for (i in 0 until sourceItems.length()) {
                    val detected = sourceItems.optJSONObject(i) ?: continue
                    val detectedName = detected.readText("item", "objeto", "descricao", "descrição")
                    if (detectedName.isBlank()) continue
                    val normalizedName = when {
                        detectedName.contains("interruptor", ignoreCase = true) -> "tomadas e interruptores"
                        detectedName.contains("teto", ignoreCase = true) || detectedName.contains("forro", ignoreCase = true) -> "Teto"
                        else -> detectedName
                    }
                    val detectedMaterial = detected.readText("material").ifBlank { "não identificado" }
                    val detectedColor = detected.readText("cor", "color").ifBlank { "não identificada" }
                    val electronic = detected.optBoolean("eletronico", detected.optBoolean("eletrico", false))
                    val isWallOrCeiling = normalizedName.contains("parede", ignoreCase = true) ||
                        normalizedName.contains("teto", ignoreCase = true) ||
                        normalizedName.contains("forro", ignoreCase = true)
                    val detectedCondition = if (isWallOrCeiling) {
                        when (detected.readText("estado", "condicao", "condição").trim().lowercase()) {
                            "pintura nova", "nova" -> "pintura nova"
                            "pintura usada", "usada" -> "pintura usada"
                            else -> "pintura usada"
                        }
                    } else if (electronic) "em bom estado funcionando" else when (detected.readText("estado", "condicao", "condição").trim().lowercase()) {
                        "pintura nova", "nova" -> "pintura nova"
                        "pintura usada", "usada" -> "pintura usada"
                        "novo", "em estado novo" -> "em estado novo"
                        "bom", "em bom estado" -> "em bom estado"
                        "regular", "em estado regular" -> "em estado regular"
                        "ruim", "mau", "em mau estado" -> "em mau estado"
                        else -> ""
                    }
                    normalizedItems.add(JSONObject().put("item", normalizedName).put("material", detectedMaterial)
                        .put("cor", detectedColor).put("estado", detectedCondition).put("eletronico", electronic))
                }
                // Ordem padrão da vistoria: porta, piso, rodapé, parede, teto.
                // Mantém a ordem original entre itens da mesma categoria e deixa os demais depois.
                fun normalizeCategory(value: String): String =
                    java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
                        .replace(Regex("\\p{Mn}+"), "")
                        .lowercase(java.util.Locale.ROOT)
                fun inspectionOrder(entry: JSONObject): Int {
                    val name = normalizeCategory(entry.optString("item"))
                    return when {
                        name == "porta" || name == "batente" || name.startsWith("batente ") || name.startsWith("porta de ") || name.startsWith("porta em ") -> 0
                        name.contains("piso") -> 1
                        name.contains("rodape") -> 2
                        name.contains("parede") -> 3
                        name.contains("teto") || name.contains("forro") -> 4
                        else -> 5
                    }
                }
                val uniqueDetectedItems = mutableListOf<JSONObject>()
                for (candidate in normalizedItems) {
                    if (uniqueDetectedItems.none { previous -> isSameDetectedItem(candidate, previous) }) {
                        uniqueDetectedItems.add(candidate)
                    }
                }
                val newOnlyItems = uniqueDetectedItems.filterNot { candidate ->
                    isAlreadyRegistered(candidate, existingDescriptions)
                }
                val orderedItems = newOnlyItems.withIndex()
                    .sortedWith(compareBy<IndexedValue<JSONObject>> { inspectionOrder(it.value) }.thenBy { it.index })
                    .map { it.value }
                detectedItems = orderedItems
                itemsJson = JSONArray(orderedItems).toString()
                diagnostic += "\\nItens reconhecidos pela IA: ${sourceItems.length()}\\nItens válidos: ${normalizedItems.size}\\nItens únicos: ${uniqueDetectedItems.size}\\nItens novos: ${orderedItems.size}\\nORDEM FINAL: " + orderedItems.mapIndexed { index, entry -> "${index + 1}. ${entry.optString("item")} (${entry.optString("material")})" }.joinToString(" | ")
                val first = orderedItems.firstOrNull()
                item = first?.optString("item").orEmpty()
                material = first?.optString("material").orEmpty()
                color = first?.optString("cor").orEmpty()
                condition = first?.optString("estado").orEmpty()
                status = when {
                    uniqueDetectedItems.isEmpty() -> "A IA não identificou itens separados. Tente uma foto mais nítida."
                    orderedItems.isEmpty() -> "Nenhum item novo: os itens reconhecidos já constam na lista deste ambiente ou estavam repetidos na própria análise. Nada será cadastrado."
                    orderedItems.any { it.optString("estado").isBlank() } -> "Foram identificados ${orderedItems.size} itens novos, mas algum estado precisa ser conferido."
                    !snapshotIsFresh -> "Análise concluída: ${orderedItems.size} item(ns) identificado(s). ATENÇÃO: não foi possível comparar com a lista atual do Devolus; confira se algum item já está cadastrado antes de preencher."
                    else -> "Análise concluída: ${orderedItems.size} item(ns) novo(s) de ${uniqueDetectedItems.size} reconhecido(s) únicos. Os já cadastrados e os repetidos na foto foram ignorados."
                }
            } catch (e: Exception) {
                diagnostic = "ETAPA: erro_na_analise\\nERRO: ${e.javaClass.simpleName}: ${e.message ?: "sem mensagem"}"
                status = "Não foi possível analisar: ${e.message ?: "verifique a internet e a chave da API"}"
            } finally {
                busy = false
            }
        }
    }

    val output = "Quantidade: \nItem: $item\nMaterial: $material\nCor: $color\nEstado: $condition"

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("EB7 💎", style = MaterialTheme.typography.headlineSmall)
                Text("Devolus • Assistente de vistoria com IA", style = MaterialTheme.typography.bodyMedium)
            }
            Surface(color = MaterialTheme.colorScheme.primary, shape = RoundedCornerShape(12.dp)) {
                Text("EB7 💎", modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.titleLarge)
            }
        }

        OutlinedTextField(
            value = apiKey,
            onValueChange = {
                apiKey = it
                settingsPrefs.edit().putString("gemini_api_key", it.trim()).apply()
            },
            label = { Text("Chave da Gemini API") },
            placeholder = { Text("Cole sua chave aqui") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            "A chave fica salva no armazenamento privado deste aparelho e continua disponível quando você fechar e abrir o EB7. Não compartilhe sua chave.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Button(onClick = { picker.launch("image/*") }, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
            Text("Escolher foto da galeria")
        }

        preview?.let { bitmap ->
            Image(bitmap.asImageBitmap(), contentDescription = "Foto selecionada", modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp))
        }

        Button(onClick = { analyzePhoto() }, modifier = Modifier.fillMaxWidth(), enabled = !busy && photo != null) {
            if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            else Text("Analisar foto com IA")
        }

        Text(status, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)

        if (detectedItems.isNotEmpty()) {
            Text("Itens encontrados na foto (${detectedItems.size})", style = MaterialTheme.typography.titleMedium)
            detectedItems.forEachIndexed { index, entry ->
                Text("${index + 1}. ${entry.optString("item")} • ${entry.optString("material")} • ${entry.optString("cor")} • ${entry.optString("estado")}", style = MaterialTheme.typography.bodySmall)
            }
        }

        Text("Dados da vistoria", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = "",
            onValueChange = {},
            readOnly = true,
            label = { Text("Quantidade (deixe em branco)") },
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(item, { item = it }, label = { Text("Item / descrição") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(material, { material = it }, label = { Text("Material") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(color, { color = it }, label = { Text("Cor") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(condition, { condition = it }, label = { Text("Estado") }, modifier = Modifier.fillMaxWidth())

        Button(
            onClick = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Ativar preenchimento automático EB7") }

        Button(
            onClick = {
                val prefs = context.getSharedPreferences("eb7_autofill", Context.MODE_PRIVATE)
                prefs.edit()
                    .putString("item", item)
                    .putString("items_json", itemsJson)
                    .putInt("item_index", 0)
                    .putString("material", material.lowercase().trim())
                    .putString("cor", color.lowercase().trim())
                    .putString("estado", condition.trim())
                    .putInt("last_filled", 0)
                    .putBoolean("state_selected", false)
                    .putString("stage", "")
                    .putString("accessibility_dump", "")
                    .putBoolean("pending", true)
                    .apply()
                val launch = context.packageManager.getLaunchIntentForPackage("com.devolus.vistoria2")
                if (launch != null) {
                    context.startActivity(launch)
                    status = "Devolus aberto. Entre na tela do item; o EB7 preencherá os campos reconhecidos."
                } else {
                    status = "Não encontrei o aplicativo Devolus instalado neste aparelho."
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = detectedItems.isNotEmpty() && detectedItems.all { it.optString("material").isNotBlank() && it.optString("cor").isNotBlank() && it.optString("estado").isNotBlank() }
        ) { Text("Abrir Devolus e preencher automaticamente") }

        Button(
            onClick = {
                val clipboard = context.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Descrição da vistoria", output))
                status = "Descrição copiada. Cole no Devolus."
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Copiar descrição para o Devolus") }

        Button(
            onClick = {
                val prefs = context.getSharedPreferences("eb7_autofill", Context.MODE_PRIVATE)
                val dump = prefs.getString("accessibility_dump", "").orEmpty()
                if (dump.isBlank()) {
                    status = "Ainda não há diagnóstico. Ative o serviço EB7 e deixe o Devolus aberto na tela do formulário por alguns segundos."
                } else {
                    val stamp = prefs.getLong("dump_timestamp", 0L)
                    val dateFormat = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss", java.util.Locale.getDefault())
                    val date = if (stamp > 0L) dateFormat.format(java.util.Date(stamp)) else "horário desconhecido"
                    val savedDescriptions = prefs.getString("existing_descriptions", "<ausente>").orEmpty()
                    val savedCount = try { org.json.JSONArray(savedDescriptions).length() } catch (_: Exception) { -1 }
                    val snapshotStamp = prefs.getLong("existing_descriptions_timestamp", 0L)
                    val snapshotDate = if (snapshotStamp > 0L) dateFormat.format(java.util.Date(snapshotStamp)) else "nunca atualizado"
                    val savedPreview = if (savedDescriptions.length > 1500) savedDescriptions.take(1500) + "...(cortado)" else savedDescriptions
                    val report = "EB7 - DIAGNÓSTICO DEVOLUS\\nCapturado: " + date +
                        "\\nEtapa: " + prefs.getString("stage", "") +
                        "\\nPreenchidos: " + prefs.getInt("last_filled", 0) +
                        "\\nLista salva no EB7: " + savedPreview +
                        "\\nQuantidade salva: " + savedCount +
                        "\\nOrigem da lista: " + prefs.getString("existing_descriptions_source", "não informada") +
                        "\\nAtualização da lista: " + snapshotDate +
                        "\\nPacote do dump: " + prefs.getString("dump_package", "não informado") +
                        "\\nDump atualizado: " + date +
                        "\\nAutomação pendente: " + prefs.getBoolean("pending", false) +
                        "\\n\\n" + dump
                    val clipboard = context.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Diagnóstico Devolus", report))
                    status = "Diagnóstico copiado. Volte aqui no ChatGPT e cole a mensagem."
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Copiar diagnóstico do Devolus") }

        OutlinedButton(onClick = {
            val report = "EB7 - DIAGNÓSTICO DA IA\\nCapturado: " + java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date()) + "\\nStatus: $status\\n\\n$diagnostic"
            val clipboard = context.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Diagnóstico EB7", report))
            status = "Diagnóstico EB7 copiado. Cole aqui no ChatGPT."
        }, modifier = Modifier.fillMaxWidth()) { Text("Copiar diagnóstico do EB7") }

        OutlinedButton(
            onClick = {
                context.getSharedPreferences("eb7_autofill", Context.MODE_PRIVATE).edit()
                    .putBoolean("pending", false)
                    .putString("stage", "stopped")
                    .apply()
                status = "Automação parada. Agora você pode fechar o formulário do Devolus normalmente."
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Parar automação EB7") }

        Text(
            "A IA sugere descrições com base apenas no que aparece na foto. Revise o resultado antes de usar na vistoria. A quantidade permanece vazia.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun isSameDetectedItem(first: JSONObject, second: JSONObject): Boolean {
    fun norm(value: String): String = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "").lowercase(java.util.Locale.ROOT)
        .replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
    fun category(value: String): String {
        val name = norm(value)
        return when {
            name.contains("rodape") -> "rodape"
            name.contains("piso") -> "piso"
            name.contains("parede") -> "parede"
            name.contains("teto") || name.contains("forro") -> "teto"
            name.contains("porta") || name.contains("batente") -> "porta"
            else -> ""
        }
    }
    val firstName = norm(first.optString("item"))
    val secondName = norm(second.optString("item"))
    val firstMaterial = norm(first.optString("material"))
    val secondMaterial = norm(second.optString("material"))
    val firstCategory = category(firstName)
    val secondCategory = category(secondName)
    if (firstCategory.isNotBlank() && firstCategory == secondCategory) {
        return firstMaterial.isBlank() || secondMaterial.isBlank() ||
            firstMaterial == "nao identificado" || secondMaterial == "nao identificado" ||
            firstMaterial == secondMaterial
    }
    val sameName = firstName == secondName || firstName.contains(secondName) || secondName.contains(firstName)
    val sameMaterial = firstMaterial.isBlank() || secondMaterial.isBlank() ||
        firstMaterial == "nao identificado" || secondMaterial == "nao identificado" ||
        firstMaterial == secondMaterial
    return sameName && sameMaterial
}

private fun isAlreadyRegistered(candidate: JSONObject, existing: JSONArray): Boolean {
    if (existing.length() == 0) return false
    fun norm(value: String): String = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "").lowercase(java.util.Locale.ROOT)
        .replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
    val name = norm(candidate.optString("item"))
    val material = norm(candidate.optString("material"))
    val category = when {
        name.contains("rodape") -> "rodape"
        name.contains("piso") -> "piso"
        name.contains("parede") -> "parede"
        name.contains("teto") || name.contains("forro") -> "teto"
        name.contains("porta") || name.contains("batente") -> "porta"
        else -> ""
    }
    for (i in 0 until existing.length()) {
        val description = norm(existing.optString(i))
        if (description.isBlank()) continue
        val sameCategory = when (category) {
            "rodape" -> description.contains("rodape")
            "piso" -> description.contains("piso")
            "parede" -> description.contains("parede")
            "teto" -> description.contains("teto") || description.contains("forro")
            "porta" -> description.contains("porta") || description.contains("batente")
            else -> {
                val aliases = when (name) {
                    "tomadas e interruptores" -> listOf("tomadas e interruptores", "tomada", "interruptor")
                    else -> listOf(name)
                }
                aliases.any { it.isNotBlank() && description.contains(it) }
            }
        }
        // Na lista do Devolus, muitas vezes o texto visível contém só o nome
        // do item. Se houver material explícito, rejeita conflito conhecido;
        // se não houver material na descrição, a categoria já identifica o item.
        val knownMaterials = listOf("laminado", "porcelanato", "ceramica", "madeira", "polietileno", "pvc", "mdf", "alvenaria", "concreto", "gesso", "pedra", "metal", "ferro")
        val candidateMaterial = when (material) {
            "polietileno", "pvc" -> setOf("polietileno", "pvc")
            else -> setOf(material)
        }
        val materialMentioned = knownMaterials.filter { description.contains(it) }
        val sameMaterial = material.isBlank() || material == "nao identificado" ||
            materialMentioned.isEmpty() || materialMentioned.any { it in candidateMaterial } ||
            (material in setOf("polietileno", "pvc") && materialMentioned.any { it in setOf("polietileno", "pvc") })
        if (sameCategory && sameMaterial) return true
    }
    return false
}

private fun callGemini(context: Context, uri: Uri, apiKey: String, existingDescriptions: JSONArray, onDiagnostic: (String) -> Unit): JSONObject {
    val bitmap = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        ?: throw IllegalStateException("foto inválida ao reabrir o arquivo")
    onDiagnostic("ETAPA: imagem_decodificada\\nDimensões: ${bitmap.width} x ${bitmap.height}")
    val scaled = resizeBitmap(bitmap, 1600)
    val bytes = ByteArrayOutputStream().use { stream ->
        scaled.compress(Bitmap.CompressFormat.JPEG, 82, stream)
        stream.toByteArray()
    }
    val imageData = Base64.encodeToString(bytes, Base64.NO_WRAP)
    onDiagnostic("ETAPA: imagem_preparada\\nOriginal: ${bitmap.width} x ${bitmap.height}\\nJPEG: ${bytes.size} bytes\\nEnviando ao Gemini...")

    val existingContext = if (existingDescriptions.length() == 0) "Nenhum item existente foi lido da lista atual." else (0 until existingDescriptions.length()).mapNotNull { existingDescriptions.optString(it).takeIf { value -> value.isNotBlank() } }.joinToString("\n")
    val prompt = """
        Analise a foto de vistoria de imóvel de forma minuciosa e responda SOMENTE com JSON válido, sem markdown.
        Retorne exatamente a chave "itens", contendo uma lista de objetos. Cada objeto deve ter exatamente: item, material, cor, estado, eletronico.
        LEIA A FOTO INTEIRA e identifique todos os elementos visíveis que possam ser cadastrados separadamente: paredes, teto/forro, piso, rodapé, portas, batentes, janelas, vidros, grades, tomadas e interruptores, luminárias, móveis, louças, metais, equipamentos e demais objetos.
        PAREDES: registre como item "Parede" (uma entrada por parede/plano claramente distinguível na foto); identifique o material da parede, por exemplo alvenaria, concreto, madeira ou pedra, somente quando visualmente sustentado.
        TETO/FORRO: sempre registre o nome do item exatamente como "Teto", mesmo quando a estrutura for um forro. Nunca escreva "Forro" no campo Item. Identifique gesso, concreto, madeira, PVC ou outro material somente quando visualmente sustentado.
        PISO E RODAPÉ — REGRA DE INSPEÇÃO OBRIGATÓRIA: antes de concluir a análise, faça uma segunda verificação visual específica da parte inferior da imagem, percorrendo toda a linha de encontro entre cada parede e o piso. Procure uma faixa/peça de acabamento que acompanha a base da parede, normalmente alguns centímetros de altura, que pode ter cor ou textura diferente da parede e do piso. Essa faixa é o RODAPÉ e deve virar um item separado sempre que houver evidência visual, mesmo que esteja parcialmente encoberta por móveis ou apareça só em um trecho. Não ignore o rodapé por ele estar junto do piso: são dois cadastros distintos. Para o piso, identifique material como laminado, cerâmica, porcelanato, madeira, pedra etc. Para o rodapé, identifique madeira, polietileno, cerâmica, porcelanato, MDF, PVC etc. Se o rodapé estiver visível mas o material não puder ser distinguido, registre item "Rodapé" e material "não identificado"; não descarte o item. Só não registre rodapé quando realmente não houver evidência visual. Não confunda rodapé com soleira, guarnição/alizar vertical da porta, sombra ou simples linha de rejunte. Analise também a porta e o batente quando visíveis. Padronize os nomes do campo item exatamente como "Porta", "Piso", "Rodapé", "Parede", "Teto"; coloque o tipo/material no campo Material (ex.: item "Piso", material "porcelanato"; item "Rodapé", material "polietileno").
        REGRA OBRIGATÓRIA PARA PAREDES E TETO: no campo estado retorne exclusivamente "pintura nova" ou "pintura usada". Use "pintura nova" quando a pintura aparentar recente, uniforme e sem sinais relevantes de uso; use "pintura usada" quando houver marcas, desgaste, manchas, retoques ou perda de uniformidade. Se a evidência for inconclusiva, classifique conservadoramente como "pintura usada". Nunca use "bom", "regular", "ruim" ou outra expressão para parede ou teto. Preencha a cor normalmente e mantenha o campo separado Pintura vazio.
        Para itens sem pintura, use estado "bom", "regular" ou "ruim" conforme danos visíveis. Para equipamentos elétricos/eletrônicos, use estado "bom".
        Não confunda cor com material. Material deve ser uma palavra simples minúscula (ex.: alvenaria, gesso, concreto, mdf, granito, metal, ferro, madeira, cerâmica); se não identificável, "não identificado". Cor deve ser uma palavra simples (ex.: branca, bege, cinza, preta, marrom); se não identificável, "não identificada".
        item: nome objetivo. Se identificar interruptor, use exatamente "tomadas e interruptores", nunca apenas "interruptor".
        eletronico: true para equipamentos elétricos/eletrônicos, como ventilador, luminária, televisão, lâmpada, aparelho e eletrodoméstico; caso contrário false.
        ORDEM OBRIGATÓRIA E FIXA DA VISTORIA: organize os resultados nesta sequência, sem pular a posição dos itens ausentes: 1º Porta (e batente associado, se identificado); 2º Piso; 3º Rodapé; 4º Parede; 5º Teto. Depois desses grupos, inclua os demais objetos identificados. Se houver mais de uma porta, piso, rodapé ou parede, mantenha esses itens juntos na posição da respectiva categoria e preserve a ordem visual entre eles. Nunca coloque piso antes da porta, rodapé antes do piso, parede antes do rodapé ou teto antes da parede. O aplicativo também reordena a lista antes de iniciar o preenchimento automático no Devolus.
        ITENS JÁ CADASTRADOS NESTE AMBIENTE (LISTA REAL LIDA DO DEVOLUS):
        $existingContext
        REGRA PRINCIPAL ANTI-DUPLICAÇÃO: compare cada item visto na foto com a lista acima. Se já existir na lista um item equivalente da mesma categoria e material, NÃO o retorne no JSON. Exemplo: se já existe "Piso de madeira..." e a nova foto mostra o mesmo piso de madeira de outro ângulo, não retorne Piso. Se já existe "Rodapé de madeira..." e a foto mostra o mesmo rodapé, não retorne Rodapé. Faça o mesmo para paredes, teto/forro, portas, tomadas, móveis e objetos. Considere variações de texto como equivalentes (ex.: "Tomadas e interruptores" e "tomadas/interruptores"). Não use mudança de ângulo, enquadramento ou iluminação como justificativa para cadastrar novamente. Retorne SOMENTE itens realmente novos que ainda não aparecem na lista. Se não houver item novo, retorne {"itens":[]}.
        Não divida um único objeto em partes, não repita itens e não cadastre sombras, reflexos, objetos sem identificação segura ou o ambiente inteiro como um item. Paredes diferentes podem ser entradas separadas somente quando forem planos distintos claramente visíveis.
        Não informe quantidade, não preencha o campo Pintura separado nem Complemento. A classificação "pintura nova/usada" deve ir no campo Estado. Não presuma o que está fora da foto.
        Exemplo: {"itens":[{"item":"Parede","material":"alvenaria","cor":"branca","estado":"pintura usada","eletronico":false},{"item":"Teto","material":"gesso","cor":"branca","estado":"pintura nova","eletronico":false},{"item":"Ventilador","material":"metal","cor":"preta","estado":"bom","eletronico":true}]}
    """.trimIndent()

    val body = JSONObject().apply {
        put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", imageData)))
        )))
        put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 0.2))
    }

    val connection = (URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent").openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        connectTimeout = 30000
        readTimeout = 60000
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
        setRequestProperty("x-goog-api-key", apiKey)
    }
    try {
        connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        onDiagnostic("ETAPA: resposta_http\\nHTTP: $code\\nModelo: gemini-3.5-flash-lite")
        val responseText = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val message = try { JSONObject(responseText).getJSONObject("error").optString("message") } catch (_: Exception) { "erro HTTP $code" }
            onDiagnostic("ETAPA: erro_http\\nHTTP: $code\\nMensagem: $message")
            throw IllegalStateException("HTTP $code: $message")
        }
        onDiagnostic("ETAPA: interpretando_resposta\\nBytes de resposta: ${responseText.length}")
        val response = JSONObject(responseText)
        val candidates = response.optJSONArray("candidates") ?: throw IllegalStateException("A IA não retornou candidatos.")
        val texts = mutableListOf<String>()
        for (i in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(i)?.optJSONObject("content")?.optJSONArray("parts") ?: continue
            for (j in 0 until parts.length()) {
                val partText = parts.optJSONObject(j)?.optString("text").orEmpty()
                if (partText.isNotBlank()) texts.add(partText)
            }
        }
        val raw = texts.firstOrNull { it.contains("{") && it.contains("}") }
            ?: throw IllegalStateException("A IA respondeu, mas não retornou JSON válido. Texto: ${texts.joinToString(" ").take(400)}")
        onDiagnostic("ETAPA: json_recebido\\nResposta: ${raw.take(1000)}")
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) throw IllegalStateException("Resposta da IA sem dados reconhecíveis.")
        return JSONObject(raw.substring(start, end + 1))
    } finally {
        connection.disconnect()
    }
}

private fun resizeBitmap(source: Bitmap, maxSide: Int): Bitmap {
    val largest = maxOf(source.width, source.height)
    if (largest <= maxSide) return source
    val scale = maxSide.toFloat() / largest.toFloat()
    return Bitmap.createScaledBitmap(source, (source.width * scale).toInt(), (source.height * scale).toInt(), true)
}


private fun JSONObject.readText(vararg names: String): String {
    for (name in names) {
        val keys = keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.equals(name, ignoreCase = true)) {
                val value = opt(key)
                if (value != null && value != JSONObject.NULL) return value.toString().trim()
            }
        }
    }
    return ""
}
