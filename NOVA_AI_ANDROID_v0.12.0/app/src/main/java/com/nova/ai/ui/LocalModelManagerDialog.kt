package com.nova.ai.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nova.ai.model.LocalModelStore

@Composable
internal fun LocalModelManagerDialog(
    models: List<LocalModelStore.ModelFile>,
    status: String,
    busy: Boolean,
    activePath: String,
    onDownload: (String, String, String) -> Unit,
    onLoad: (LocalModelStore.ModelFile) -> Unit,
    onDelete: (LocalModelStore.ModelFile) -> Unit,
    onDismiss: () -> Unit
) {
    var url by remember { mutableStateOf("") }
    var fileName by remember { mutableStateOf("nova-model.gguf") }
    var sha256 by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("إدارة النماذج المحلية") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("التنزيل يتطلب رابط HTTPS وبصمة SHA-256 موثوقة من ناشر النموذج. لا تضع مفاتيح API هنا.", fontSize = 11.sp)
                OutlinedTextField(
                    value = url, onValueChange = { url = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("رابط ملف GGUF (HTTPS)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true
                )
                OutlinedTextField(
                    value = fileName, onValueChange = { fileName = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("اسم الملف") }, singleLine = true
                )
                OutlinedTextField(
                    value = sha256, onValueChange = { sha256 = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("SHA-256 (64 خانة)") }, singleLine = true
                )
                Button(
                    onClick = { onDownload(url.trim(), fileName.trim(), sha256.trim()) },
                    enabled = !busy && url.startsWith("https://") && fileName.endsWith(".gguf", true) && sha256.matches(Regex("[a-fA-F0-9]{64}")),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("تنزيل والتحقق من النموذج") }

                Text("النماذج الموجودة على هذا الجهاز", fontSize = 12.sp)
                if (models.isEmpty()) Text("لا توجد ملفات GGUF بعد.", fontSize = 11.sp)
                LazyColumn(modifier = Modifier.fillMaxWidth().height(150.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(models, key = { it.file.absolutePath }) { model ->
                        Column(modifier = Modifier.fillMaxWidth().padding(5.dp)) {
                            Text(model.file.name, fontSize = 11.sp)
                            Text("${model.sizeBytes / (1024 * 1024)} MB • SHA-256 ${model.sha256.take(12)}…", fontSize = 9.sp)
                            Row {
                                Button(
                                    onClick = { onLoad(model) },
                                    enabled = !busy && activePath != model.file.absolutePath,
                                    modifier = Modifier.weight(1f)
                                ) { Text(if (activePath == model.file.absolutePath) "محمّل" else "تحميل للمحرك", fontSize = 10.sp) }
                                Spacer(Modifier.width(6.dp))
                                OutlinedButton(
                                    onClick = { onDelete(model) },
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f)
                                ) { Text("حذف", fontSize = 10.sp) }
                            }
                        }
                    }
                }
                if (busy) CircularProgressIndicator()
                if (status.isNotBlank()) Text(status, fontSize = 10.sp)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("إغلاق") } }
    )
}
