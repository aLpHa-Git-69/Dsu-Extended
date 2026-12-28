package com.dsu.extended.ui.sdialogs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import com.dsu.extended.R
import com.dsu.extended.model.DsuPartitionSpec
import com.dsu.extended.model.SelectedPartitionImage
import com.dsu.extended.ui.components.CustomBottomSheet
import com.dsu.extended.ui.components.buttons.PrimaryButton
import com.dsu.extended.ui.components.buttons.SecondaryButton

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PartitionTargetSheet(
    item: SelectedPartitionImage,
    usedPartitions: Set<String>,
    onConfirm: (partitionName: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var input by remember(item.id) { mutableStateOf(item.partitionName) }
    val normalized = DsuPartitionSpec.normalizePartitionName(input)
    val isValid = DsuPartitionSpec.isSupportedPartitionName(normalized)
    val isDuplicate = normalized != item.partitionName && normalized in usedPartitions

    CustomBottomSheet(
        title = stringResource(id = R.string.partition_target_title),
        icon = Icons.Rounded.Storage,
        onDismiss = onDismiss,
    ) { hideSheet ->
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(id = R.string.partition_target_description, item.fileName),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                DsuPartitionSpec.KNOWN_PARTITIONS.forEach { preset ->
                    FilterChip(
                        selected = normalized == preset,
                        onClick = { input = preset },
                        label = {
                            Text(
                                text = "/$preset",
                                fontFamily = FontFamily.Monospace,
                            )
                        },
                    )
                }
            }

            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                singleLine = true,
                label = { Text(stringResource(id = R.string.partition_target_custom_label)) },
                supportingText = {
                    when {
                        !isValid -> Text(
                            text = stringResource(id = R.string.partition_target_invalid),
                            color = MaterialTheme.colorScheme.error,
                        )

                        isDuplicate -> Text(
                            text = stringResource(id = R.string.partition_target_duplicate, "/$normalized"),
                            color = MaterialTheme.colorScheme.error,
                        )

                        else -> Text(
                            text = stringResource(id = R.string.partition_target_hint, "/$normalized"),
                        )
                    }
                },
                isError = !isValid || isDuplicate,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SecondaryButton(
                    text = stringResource(id = R.string.cancel),
                    onClick = {
                        scope.launch {
                            hideSheet()
                            onDismiss()
                        }
                    },
                )
                Spacer(modifier = Modifier.width(8.dp))
                PrimaryButton(
                    text = stringResource(id = R.string.partitions_confirm),
                    isEnabled = isValid && !isDuplicate,
                    onClick = {
                        scope.launch {
                            hideSheet()
                            onConfirm(normalized)
                        }
                    },
                )
            }
        }
    }
}
