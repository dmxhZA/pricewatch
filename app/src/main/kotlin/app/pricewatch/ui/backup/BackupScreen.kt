package app.pricewatch.ui.backup

import android.net.Uri
import java.io.FileNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pricewatch.data.export.BackupScope
import app.pricewatch.data.export.ImportPlan
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.Provider
import app.pricewatch.ui.common.appContainer
import app.pricewatch.ui.lock.rememberUnlockRequest
import app.pricewatch.ui.lock.UnlockOutcome
import app.pricewatch.ui.lock.UnlockResult
import app.pricewatch.ui.lock.rememberRequestName
import app.pricewatch.ui.theme.PriceWatchTheme

/** Passwords shorter than this get a warning; they are allowed. */
private const val SHORT_PASSWORD = 8

@Composable
fun BackupRoute(onBack: () -> Unit) {
  val container = appContainer()
  val resolver = LocalContext.current.applicationContext.contentResolver
  val viewModel =
    viewModel {
      BackupViewModel(
        container.exporter,
        container.importer,
        container.settingsStore,
        object : BackupFiles {
          // "wt" truncates a file the user chose to overwrite.
          // Null when the app holding the document has just crashed: an I/O failure like any other.
          override fun openOutput(uri: Uri) = resolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException("No file at $uri")

          override fun openInput(uri: Uri) = resolver.openInputStream(uri) ?: throw FileNotFoundException("No file at $uri")
        },
      )
    }
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  // A full backup holds the portfolio, and a full restore replaces it: both ask for the lock.
  val unlock = rememberUnlockRequest()
  val guard = container.portfolioGuard
  val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip"), viewModel::save)
  val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), viewModel::open)
  // Outcomes come to this screen as it is now, with its current file picker: the phone may have
  // turned while the prompt was open. The backup's choices wait in the view model meanwhile.
  val saveRequest = rememberRequestName("save-all")
  val restoreRequest = rememberRequestName("restore-all")
  UnlockOutcome(saveRequest) { result ->
    when (result) {
      UnlockResult.UNLOCKED -> {
        guard.unlock()
        saveLauncher.launch(viewModel.suggestedFileName())
      }
      // No screen lock on the phone: nothing to ask for, as turning the lock off would allow.
      UnlockResult.UNAVAILABLE -> saveLauncher.launch(viewModel.suggestedFileName())
      UnlockResult.CANCELLED -> viewModel.save(null) // drops the waiting choices and password
    }
  }
  UnlockOutcome(restoreRequest) { result ->
    if (result == UnlockResult.UNLOCKED) guard.unlock()
    if (result != UnlockResult.CANCELLED) viewModel.restore()
  }
  BackupScreen(
    state = state,
    onScopeChange = viewModel::setScope,
    onProtectChange = viewModel::setProtect,
    onSave = { password ->
      viewModel.prepareSave(password)
      if (state.scope == BackupScope.ALL && guard.isLocked() && unlock.available) unlock.ask(saveRequest)
      else saveLauncher.launch(viewModel.suggestedFileName())
    },
    // Some file managers label zips as plain binary files.
    onChooseBackup = { openLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
    onUnlock = viewModel::unlock,
    onRestore = {
      val plan = (state.restore as? RestoreStep.Ready)?.plan
      if (plan?.scope == BackupScope.ALL && guard.isLocked() && unlock.available) unlock.ask(restoreRequest) else viewModel.restore()
    },
    onCancelRestore = viewModel::cancelRestore,
    onMessageShown = viewModel::messageShown,
    onBack = onBack,
  )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(
  state: BackupUiState,
  onScopeChange: (BackupScope) -> Unit,
  onProtectChange: (Boolean) -> Unit,
  /** With the password, or null for none. */
  onSave: (CharArray?) -> Unit,
  onChooseBackup: () -> Unit,
  onUnlock: (CharArray) -> Unit,
  onRestore: () -> Unit,
  onCancelRestore: () -> Unit,
  onMessageShown: () -> Unit,
  onBack: () -> Unit,
) {
  val snackbar = remember { SnackbarHostState() }
  LaunchedEffect(state.message) {
    state.message?.let {
      snackbar.showSnackbar(it)
      onMessageShown()
    }
  }
  Scaffold(
    topBar = {
      TopAppBar(
        navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
        title = { Text("Back up & restore") },
      )
    },
    snackbarHost = { SnackbarHost(snackbar) },
  ) { innerPadding ->
    Column(Modifier.padding(innerPadding).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
      SectionTitle("Back up")
      SaveSection(state, onScopeChange, onProtectChange, onSave)
      HorizontalDivider(Modifier.padding(top = 16.dp))
      SectionTitle("Restore")
      RestoreSection(state, onChooseBackup, onUnlock, onRestore, onCancelRestore)
    }
  }
}

@Composable
private fun SaveSection(
  state: BackupUiState,
  onScopeChange: (BackupScope) -> Unit,
  onProtectChange: (Boolean) -> Unit,
  onSave: (CharArray?) -> Unit,
) {
  Column(Modifier.selectableGroup()) {
    ScopeChoice(BackupScope.WATCHLIST, "Watchlist only", "Your assets, their names and sections. About 1 KB.", state.scope, onScopeChange)
    ScopeChoice(
      BackupScope.ALL,
      "Everything",
      "The watchlist, your settings and your portfolio with its history.",
      state.scope,
      onScopeChange,
    )
  }
  Row(
    Modifier.fillMaxWidth()
      .heightIn(min = 56.dp)
      .toggleable(value = state.protect, enabled = state.work == null, role = Role.Switch, onValueChange = onProtectChange)
      .padding(horizontal = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f)) {
      Text("Protect with a password", style = MaterialTheme.typography.bodyLarge)
      Text(
        "Without the password the backup can't be opened, not even by you.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    Switch(checked = state.protect, onCheckedChange = null, enabled = state.work == null)
  }
  // Kept only while the screen is open: never saved with the screen's state.
  var password by remember { mutableStateOf("") }
  var confirmation by remember { mutableStateOf("") }
  var visible by remember { mutableStateOf(false) }
  val mismatch = state.protect && confirmation.isNotEmpty() && confirmation != password
  if (state.protect) {
    PasswordField("Password", password, { password = it }, visible, { visible = !visible }, ImeAction.Next)
    PasswordField("Repeat password", confirmation, { confirmation = it }, visible, { visible = !visible }, ImeAction.Done, isError = mismatch)
    when {
      mismatch -> Paragraph("The passwords don't match.", isError = true)
      password.isNotEmpty() && password.length < SHORT_PASSWORD ->
        Paragraph("A short password is easy to guess. Use at least $SHORT_PASSWORD characters, or a few words.")
    }
  }
  Paragraph("The Twelve Data API key is never included. Enter it again after restoring on a new phone.")
  val ready = !state.protect || (password.isNotEmpty() && password == confirmation)
  Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    Button(
      onClick = {
        onSave(if (state.protect) password.toCharArray() else null)
        // Handed over: the fields let go of it rather than keep it until the screen closes.
        password = ""
        confirmation = ""
      },
      enabled = ready && state.work == null,
    ) {
      Text("Save backup")
    }
    if (state.work == BackupWork.SAVING) Progress()
  }
}

@Composable
private fun RestoreSection(
  state: BackupUiState,
  onChooseBackup: () -> Unit,
  onUnlock: (CharArray) -> Unit,
  onRestore: () -> Unit,
  onCancelRestore: () -> Unit,
) {
  Paragraph("Choose a PriceWatch backup. You'll see what it holds before anything changes.")
  Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    OutlinedButton(onClick = onChooseBackup, enabled = state.work == null) { Text("Choose backup") }
    if (state.work == BackupWork.OPENING) Progress()
  }
  when (val step = state.restore) {
    null -> {}
    is RestoreStep.NeedsPassword -> {
      var password by remember { mutableStateOf("") }
      var visible by remember { mutableStateOf(false) }
      Paragraph("This backup is protected with a password.")
      PasswordField("Backup password", password, { password = it }, visible, { visible = !visible }, ImeAction.Done, isError = step.wrong)
      if (step.wrong) Paragraph("Wrong password, or the file is damaged.", isError = true)
      Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
          onClick = {
            onUnlock(password.toCharArray())
            password = ""
          },
          enabled = password.isNotEmpty() && state.work == null,
        ) {
          Text("Open")
        }
        TextButton(onClick = onCancelRestore) { Text("Cancel") }
      }
    }
    // Restoring waits until a save in progress is done: one operation at a time.
    is RestoreStep.Ready -> Preview(step.plan, busy = state.work != null, restoring = state.work == BackupWork.RESTORING, onRestore, onCancelRestore)
  }
}

@Composable
private fun Preview(plan: ImportPlan, busy: Boolean, restoring: Boolean, onRestore: () -> Unit, onCancel: () -> Unit) {
  var confirming by remember { mutableStateOf(false) }
  Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(
      when (plan.scope) {
        BackupScope.WATCHLIST -> "Watchlist backup"
        BackupScope.ALL -> "Full backup"
      } + (plan.exportedAt?.let { " from ${it.take(10)}" } ?: ""),
      style = MaterialTheme.typography.titleMedium,
    )
    // Counted once per backup, not on every recomposition: a full one can have many thousand days.
    val summary = remember(plan) { plan.summary() }
    summary.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
    if (plan.skipped.isNotEmpty()) {
      Text(
        // A newer app's values, or damaged ones: the entries name which.
        "Some entries can't be restored: " + plan.skipped.joinToString(", "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
  Row(
    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    when (plan.scope) {
      BackupScope.WATCHLIST -> Button(onClick = onRestore, enabled = !busy) { Text("Add to watchlist") }
      BackupScope.ALL -> Button(onClick = { confirming = true }, enabled = !busy) { Text("Replace all data") }
    }
    TextButton(onClick = onCancel, enabled = !restoring) { Text("Cancel") }
    if (restoring) Progress()
  }
  if (confirming) {
    AlertDialog(
      onDismissRequest = { confirming = false },
      title = { Text("Replace all data?") },
      text = { Text("Your watchlist, settings and portfolio are replaced with the backup's. Your API key stays.") },
      confirmButton = {
        TextButton(
          onClick = {
            confirming = false
            onRestore()
          }
        ) {
          Text("Replace")
        }
      },
      dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
    )
  }
}

/** What a backup holds, line by line, for the preview. */
internal fun ImportPlan.summary(): List<String> = buildList {
  val count = assets.size
  val added = newAssets.size
  add(
    when (scope) {
      BackupScope.WATCHLIST -> "Watchlist: ${plural(count, "asset")}, ${if (added == 0) "none new" else "$added new"}"
      BackupScope.ALL -> "Watchlist: ${plural(count, "asset")}"
    }
  )
  portfolio?.let { add("Portfolio: ${plural(it.holdings.size, "holding")}, ${plural(it.days.map { day -> day.date }.distinct().size, "recorded day")}") }
  settings?.let { add("Settings: refresh, news, portfolio currency and updates") }
}

private fun plural(count: Int, noun: String) = if (count == 1) "1 $noun" else "$count ${noun}s"

@Composable
private fun ScopeChoice(scope: BackupScope, title: String, detail: String, selected: BackupScope, onChange: (BackupScope) -> Unit) {
  Row(
    Modifier.fillMaxWidth()
      .heightIn(min = 56.dp)
      .selectable(selected = scope == selected, role = Role.RadioButton, onClick = { onChange(scope) })
      .padding(horizontal = 16.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    RadioButton(selected = scope == selected, onClick = null)
    Column(Modifier.padding(start = 16.dp)) {
      Text(title, style = MaterialTheme.typography.bodyLarge)
      Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

@Composable
private fun PasswordField(
  label: String,
  value: String,
  onChange: (String) -> Unit,
  visible: Boolean,
  onToggleVisible: () -> Unit,
  imeAction: ImeAction,
  isError: Boolean = false,
) {
  OutlinedTextField(
    value = value,
    onValueChange = onChange,
    label = { Text(label) },
    singleLine = true,
    isError = isError,
    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = imeAction),
    trailingIcon = { TextButton(onClick = onToggleVisible) { Text(if (visible) "Hide" else "Show") } },
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
  )
}

@Composable
private fun Progress() {
  CircularProgressIndicator(Modifier.padding(start = 16.dp).size(24.dp), strokeWidth = 2.dp)
}

@Composable
private fun SectionTitle(text: String) {
  Text(
    text,
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
  )
}

@Composable
private fun Paragraph(text: String, isError: Boolean = false) {
  Text(
    text,
    style = MaterialTheme.typography.bodyMedium,
    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
  )
}

@Preview(showBackground = true, heightDp = 1000)
@Composable
private fun RestorePreview() {
  val bitcoin = Asset(Provider.COINBASE, "BTC-USD", "Bitcoin", AssetType.CRYPTO, "Coinbase", "USD")
  val apple = Asset(Provider.TWELVE_DATA, "AAPL", "Apple Inc.", AssetType.STOCK, "NASDAQ", "USD")
  val plan =
    ImportPlan(
      scope = BackupScope.WATCHLIST,
      exportedAt = "2026-12-23T10:15:30Z",
      assets = listOf(bitcoin, apple),
      newAssets = listOf(bitcoin),
      sectionOrder = emptyList(),
      settings = null,
      portfolio = null,
      skipped = listOf("Asset XYZ (provider SOME_FUTURE_EXCHANGE)"),
    )
  PriceWatchTheme {
    BackupScreen(
      state = BackupUiState(restore = RestoreStep.Ready(plan)),
      onScopeChange = {},
      onProtectChange = {},
      onSave = {},
      onChooseBackup = {},
      onUnlock = {},
      onRestore = {},
      onCancelRestore = {},
      onMessageShown = {},
      onBack = {},
    )
  }
}

@Preview(showBackground = true, heightDp = 900)
@Composable
private fun BackupPreview() {
  PriceWatchTheme {
    BackupScreen(
      state = BackupUiState(scope = BackupScope.ALL, protect = true),
      onScopeChange = {},
      onProtectChange = {},
      onSave = {},
      onChooseBackup = {},
      onUnlock = {},
      onRestore = {},
      onCancelRestore = {},
      onMessageShown = {},
      onBack = {},
    )
  }
}
