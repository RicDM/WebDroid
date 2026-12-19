package com.webdroid.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.webdroid.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var viewBinding: ActivityMainBinding
    private var cameraService: CameraService? = null
    private var isBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as CameraService.LocalBinder
            cameraService = binder.getService()
            isBound = true
            Log.i(TAG, "Bound to CameraService")

            cameraService?.connectionListener = { connected ->
                updateStatusUI(connected)
            }
            updateStatusUI()

            cameraService?.onCameraChanged = { _, _ ->
                updateStatusUI()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cameraService = null
            isBound = false
            Log.w(TAG, "Disconnected from CameraService")
        }
    }

    private val activityResultLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val allGranted = REQUIRED_PERMISSIONS.all { permissions[it] == true || ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
            if (allGranted) {
                startAndBindService()
            } else {
                Toast.makeText(this, "Permissões de câmera e áudio são necessárias.", Toast.LENGTH_SHORT).show()
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)

        viewBinding.tvAppVersion.text =
            "Versão atual: ${BuildConfig.VERSION_NAME} (Build #${BuildConfig.VERSION_CODE})"

        viewBinding.btnCheckUpdate.setOnClickListener {
            checkUpdatesFromUI()
        }

        viewBinding.btnGithubToken.setOnClickListener {
            showGithubTokenDialog()
        }

        viewBinding.btnCloseApp.setOnClickListener {
            val intent = Intent(this, CameraService::class.java).apply {
                action = CameraService.ACTION_STOP_SERVICE
            }
            startService(intent)
            finish()
        }

        checkUpdatesSilently()

        if (allPermissionsGranted()) {
            startAndBindService()
        } else {
            requestPermissions()
        }
    }

    private fun updateStatusUI(connected: Boolean? = null) {
        val isConn = connected ?: (cameraService?.isClientConnected == true || cameraService?.isStreaming == true)
        runOnUiThread {
            if (isConn) {
                val res = cameraService?.let {
                    "${it.getCurrentTargetResolutionWidth()}x${it.getCurrentTargetResolutionHeight()} • ${it.getCurrentTargetFps()} FPS"
                } ?: ""
                viewBinding.tvStatus.text = if (res.isNotEmpty()) {
                    "🟢 Conectado ao PC\n$res"
                } else {
                    "🟢 Conectado ao PC"
                }
                viewBinding.tvStatus.setTextColor(0xFF4CAF50.toInt())
            } else {
                viewBinding.tvStatus.text = "Aguardando Conexão (USB / Wi-Fi)"
                viewBinding.tvStatus.setTextColor(0xFFFFFFFF.toInt())
                refreshLocalIpStatus()
            }
        }
    }

    private fun refreshLocalIpStatus() {
        Thread {
            try {
                val wifiIp = NetworkDiscovery.getLocalWifiIpAddress(this)
                runOnUiThread {
                    if (cameraService?.isClientConnected != true && cameraService?.isStreaming != true) {
                        if (wifiIp != null) {
                            viewBinding.tvStatus.text = "🟡 Aguardando Conexão...\n📶 Wi-Fi: $wifiIp:54321 • 🔌 USB"
                        } else {
                            viewBinding.tvStatus.text = "🟡 Aguardando Conexão (USB / Wi-Fi)"
                        }
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun checkUpdatesSilently() {
        lifecycleScope.launch {
            val result = GitHubUpdater.checkForUpdate(this@MainActivity)
            if (result is GitHubUpdater.CheckResult.UpdateAvailable && !isFinishing && !isDestroyed) {
                showUpdateAvailableDialog(result.release)
            }
        }
    }

    private fun showGithubTokenDialog() {
        val input = EditText(this).apply {
            hint = "github_pat_... (vazio para remover)"
            setText(GitHubUpdater.getSavedToken(this@MainActivity))
            setSingleLine()
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Token GitHub")
            .setMessage("Necessário apenas se o repositório for privado (permissão Contents: Read-only).")
            .setView(container)
            .setPositiveButton("Salvar") { _, _ ->
                val token = input.text.toString().trim()
                GitHubUpdater.saveToken(this, token)
                Toast.makeText(
                    this,
                    if (token.isNotEmpty()) "Token salvo!" else "Token removido.",
                    Toast.LENGTH_SHORT
                ).show()
                if (token.isNotEmpty()) {
                    checkUpdatesFromUI()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun checkUpdatesFromUI() {
        viewBinding.btnCheckUpdate.isEnabled = false
        viewBinding.btnCheckUpdate.text = "Verificando..."
        viewBinding.tvUpdateStatus.visibility = View.VISIBLE
        viewBinding.tvUpdateStatus.text = "Consultando GitHub Releases..."

        lifecycleScope.launch {
            when (val result = GitHubUpdater.checkForUpdate(this@MainActivity)) {
                is GitHubUpdater.CheckResult.UpdateAvailable -> {
                    viewBinding.tvUpdateStatus.text = "Nova versão disponível: ${result.release.releaseName}"
                    showUpdateAvailableDialog(result.release)
                }
                is GitHubUpdater.CheckResult.UpToDate -> {
                    viewBinding.tvUpdateStatus.text =
                        "Você já está na versão mais recente (Build #${result.currentBuild})."
                }
                is GitHubUpdater.CheckResult.Error -> {
                    viewBinding.tvUpdateStatus.text = result.message
                }
            }
            viewBinding.btnCheckUpdate.isEnabled = true
            viewBinding.btnCheckUpdate.text = "Verificar Atualizações"
        }
    }

    private fun showUpdateAvailableDialog(release: GitHubUpdater.ReleaseInfo) {
        val sizeMb = if (release.apkSizeBytes > 0) {
            String.format("%.1f MB", release.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            "tamanho desconhecido"
        }
        val notes = if (release.releaseNotes.isNotBlank()) {
            "\n\nNotas:\n${release.releaseNotes}"
        } else {
            ""
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Atualização disponível")
            .setMessage("Nova build encontrada no GitHub: ${release.releaseName} ($sizeMb).$notes\n\nDeseja baixar e instalar agora?")
            .setPositiveButton("Atualizar") { _, _ ->
                startUpdateDownload(release)
            }
            .setNegativeButton("Depois", null)
            .show()
    }

    private fun startUpdateDownload(release: GitHubUpdater.ReleaseInfo) {
        if (!GitHubUpdater.canInstallPackages(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Permissão necessária")
                .setMessage("Para atualizar o WebDroid diretamente, permita a instalação de apps desconhecidos para o WebDroid nas configurações do Android.")
                .setPositiveButton("Abrir Configurações") { _, _ ->
                    startActivity(GitHubUpdater.createInstallPermissionIntent(this))
                }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val statusText = TextView(this).apply {
            text = "Baixando ${release.releaseName}..."
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        container.addView(statusText)
        container.addView(progressBar)

        val progressDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Baixando atualização")
            .setView(container)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val result = GitHubUpdater.downloadApk(this@MainActivity, release) { percent ->
                if (percent >= 0) {
                    progressBar.isIndeterminate = false
                    progressBar.progress = percent
                    statusText.text = "Baixando ${release.releaseName}... $percent%"
                } else {
                    progressBar.isIndeterminate = true
                    statusText.text = "Baixando ${release.releaseName}..."
                }
            }

            if (!isFinishing && !isDestroyed) {
                progressDialog.dismiss()
                result.onSuccess { apkFile ->
                    try {
                        GitHubUpdater.installApk(this@MainActivity, apkFile)
                    } catch (e: Exception) {
                        Toast.makeText(
                            this@MainActivity,
                            "Erro ao abrir instalador: ${e.localizedMessage}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }.onFailure { error ->
                    Toast.makeText(
                        this@MainActivity,
                        "Erro no download: ${error.localizedMessage}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun startAndBindService() {
        val intent = Intent(this, CameraService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun requestPermissions() {
        activityResultLauncher.launch(REQUIRED_PERMISSIONS)
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) {
            instance = null
        }
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }

    companion object {
        private const val TAG = "WebDroid"
        var instance: MainActivity? = null
            private set
        private val REQUIRED_PERMISSIONS = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.INTERNET
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }
}
