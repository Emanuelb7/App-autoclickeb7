package br.com.eb7.devolusvistoria

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.ImageDecoder
import android.content.Context
import android.os.Build
import android.provider.MediaStore

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { InspectionScreen(this) } }
    }
}

@Composable
fun InspectionScreen(context: Context) {
    var photo by remember { mutableStateOf<Uri?>(null) }
    var quantity by remember { mutableStateOf("1") }
    var item by remember { mutableStateOf("") }
    var material by remember { mutableStateOf("") }
    var color by remember { mutableStateOf("") }
    var state by remember { mutableStateOf("Bom") }
    var note by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { photo = it }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Devolus Vistoria", style = MaterialTheme.typography.headlineMedium)
        Text("Selecione uma foto e preencha os dados para copiar para a vistoria.")
        Button(onClick = { picker.launch("image/*") }, modifier = Modifier.fillMaxWidth()) { Text("Escolher foto da galeria") }
        photo?.let { uri ->
            val bitmap = remember(uri) {
                try {
                    if (Build.VERSION.SDK_INT >= 28) ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri))
                    else @Suppress("DEPRECATION") MediaStore.Images.Media.getBitmap(context.contentResolver, uri)
                } catch (_: Exception) { null }
            }
            bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().heightIn(max = 260.dp)) }
        }
        OutlinedTextField(quantity, { quantity = it }, label = { Text("Quantidade") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(item, { item = it }, label = { Text("Item / descrição") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(material, { material = it }, label = { Text("Material") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(color, { color = it }, label = { Text("Cor") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(state, { state = it }, label = { Text("Estado") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(note, { note = it }, label = { Text("Observações") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
        val output = "Quantidade: $quantity\nItem: $item\nMaterial: $material\nCor: $color\nEstado: $state\nObservações: $note"
        Button(onClick = { val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager; clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Descrição da vistoria", output)) }, modifier = Modifier.fillMaxWidth()) { Text("Copiar descrição") }
        Text("Versão inicial: organiza os dados e copia o texto. A identificação automática por IA e o preenchimento direto no Devolus ainda não estão integrados.")
    }
}
