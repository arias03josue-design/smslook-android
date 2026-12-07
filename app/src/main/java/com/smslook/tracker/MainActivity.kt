package com.smslook.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.smslook.tracker.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val prefs by lazy { Prefs(this) }
    private val api = GpsApi()
    private var vehicles = emptyList<Vehicle>()
    private var matching = emptyList<Vehicle>()
    private var selected: Vehicle? = null
    private var loadedFor: Session? = null
    private var request: Job? = null
    private var checkingPermissions = false
    private var error = ""
    private val backToVehicles = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            selected = null
            render()
        }
    }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "route" && prefs.route == null) {
            selected = null
            loadedFor = null
        }
        render()
        if (key == "route" && prefs.route == null) loadVehicles()
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        afterBasePermissions()
    }

    private val backgroundLocation = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        continueTracking()
    }

    private val backgroundSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        continueTracking()
    }

    private val receiveSmsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        render()
    }

    private fun afterBasePermissions() {
        if (!hasLocation()) {
            checkingPermissions = false
            error = getString(R.string.location_required)
            render()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            val option = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                packageManager.backgroundPermissionOptionLabel
            } else {
                getString(R.string.background_location_option)
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.background_location)
                .setMessage(getString(R.string.background_location_message, option))
                .setPositiveButton(R.string.continue_label) { _, _ -> askForBackgroundLocation() }
                .setNegativeButton(R.string.skip) { _, _ -> continueTracking() }
                .setOnCancelListener { continueTracking() }
                .show()
        } else {
            continueTracking()
        }
    }

    private fun askForBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            try {
                backgroundSettings.launch(settings)
                return
            } catch (_: ActivityNotFoundException) {
                // Si el fabricante no ofrece esa pantalla, usa la solicitud del sistema.
            }
        }
        backgroundLocation.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onBackPressedDispatcher.addCallback(this, backToVehicles)
        val vehicleId = savedInstanceState?.getString("vehicleId")
        if (vehicleId != null) {
            selected = Vehicle(vehicleId, savedInstanceState.getString("vehiclePlate").orEmpty(),
                savedInstanceState.getString("vehicleMake").orEmpty(), savedInstanceState.getString("vehicleModel").orEmpty())
        }

        binding.login.setOnClickListener { login() }
        binding.reload.setOnClickListener { loadVehicles() }
        binding.activate.setOnClickListener { requestPermissions() }
        binding.enableSms.setOnClickListener { receiveSmsPermission.launch(Manifest.permission.RECEIVE_SMS) }
        binding.switchAccount.setOnClickListener {
            if (prefs.route == null) {
                selected = null
                loadedFor = null
                vehicles = emptyList()
                matching = emptyList()
                error = ""
                prefs.officeEvent = ""
                prefs.event = ""
                prefs.invalidateSession()
                binding.username.text?.clear()
                binding.plate.text?.clear()
                render()
            }
        }
        binding.plate.doAfterTextChanged { filterVehicles() }
        binding.vehicles.setOnItemClickListener { _, _, position, _ ->
            selected = matching.getOrNull(position)
            hideKeyboard()
            render()
        }
        render()
    }

    override fun onStart() {
        super.onStart()
        prefs.storage.registerOnSharedPreferenceChangeListener(listener)
        render()
        loadVehicles()
        if (prefs.route != null && hasLocation()) startService()
    }

    override fun onStop() {
        prefs.storage.unregisterOnSharedPreferenceChangeListener(listener)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        selected?.let { vehicle ->
            outState.putString("vehicleId", vehicle.id)
            outState.putString("vehiclePlate", vehicle.plate)
            outState.putString("vehicleMake", vehicle.make)
            outState.putString("vehicleModel", vehicle.model)
        }
        super.onSaveInstanceState(outState)
    }

    private fun login() {
        val username = binding.username.text.toString().trim()
        val password = binding.password.text.toString()
        if (username.isEmpty() || password.isEmpty()) {
            error = getString(R.string.credentials_required)
            render()
            return
        }
        hideKeyboard()
        runRequest {
            val session = api.login(username, password)
            val route = prefs.route
            check(route == null || (session.role == MobileRole.CHOFER && route.driverId == session.userId)) {
                getString(R.string.different_driver)
            }
            binding.password.text?.clear()
            if (session.role == MobileRole.OFICINA) {
                prefs.saveLogin(session, null, null)
                if (!has(Manifest.permission.RECEIVE_SMS)) {
                    receiveSmsPermission.launch(Manifest.permission.RECEIVE_SMS)
                }
            } else {
                prefs.saveLogin(session, api.settings(session), api.smsSigningKey(session))
                if (route == null) updateVehicles(session)
                else if (hasLocation()) startService(syncNow = true)
            }
        }
    }

    private fun loadVehicles() {
        val session = prefs.session ?: return
        if (session.role != MobileRole.CHOFER || prefs.route != null || loadedFor == session || request?.isActive == true) return
        runRequest { updateVehicles(session) }
    }

    private suspend fun updateVehicles(session: Session) {
        vehicles = api.vehicles(session)
        loadedFor = session
        filterVehicles()
    }

    private fun filterVehicles() {
        val query = binding.plate.text.toString().filter(Char::isLetterOrDigit)
        matching = vehicles.filter { it.plate.contains(query, ignoreCase = true) }
        binding.vehicles.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, matching)
        render()
    }

    private fun runRequest(block: suspend () -> Unit) {
        if (request?.isActive == true) return
        val signingIn = prefs.session == null
        error = ""
        request = lifecycleScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ApiFailure) {
                if (!signingIn && (failure.status == 401 || failure.status == 403)) prefs.invalidateSession()
                error = failure.message
            } catch (_: java.io.IOException) {
                error = getString(R.string.api_unavailable)
            } catch (failure: Exception) {
                error = failure.localizedMessage ?: getString(R.string.api_unavailable)
            } finally {
                request = null
                render()
            }
        }
        render()
    }

    private fun requestPermissions() {
        checkingPermissions = true
        error = ""
        render()
        val needed = buildList {
            if (!hasLocation()) {
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (!has(Manifest.permission.SEND_SMS)) add(Manifest.permission.SEND_SMS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !has(Manifest.permission.POST_NOTIFICATIONS)) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isEmpty()) afterBasePermissions() else permissions.launch(needed.toTypedArray())
    }

    private fun continueTracking() {
        checkingPermissions = false
        val activating = prefs.route == null
        if (activating) {
            val session = prefs.session ?: return render()
            val vehicle = selected ?: return render()
            prefs.prepareRoute(session, vehicle)
        }
        if (prefs.route != null && hasLocation()) startService()
        if (activating) requestBatteryExemption()
        render()
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val power = getSystemService(PowerManager::class.java) ?: return
        if (!power.isIgnoringBatteryOptimizations(packageName)) {
            val settings = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            try {
                startActivity(settings)
            } catch (_: ActivityNotFoundException) {
                // Algunos dispositivos no ofrecen esta pantalla.
            }
        }
    }

    private fun startService(syncNow: Boolean = false) {
        try {
            TrackingService.start(this, syncNow)
        } catch (_: RuntimeException) {
            error = getString(R.string.tracking_unavailable)
            render()
        }
    }

    private fun render() {
        val session = prefs.session
        val route = prefs.route
        val vehicle = selected
        val busy = request?.isActive == true
        val driver = session?.role == MobileRole.CHOFER
        val office = session?.role == MobileRole.OFICINA
        val picking = driver && route == null && vehicle == null
        val canReceiveSms = has(Manifest.permission.RECEIVE_SMS)
        backToVehicles.isEnabled = vehicle != null && route == null && !checkingPermissions
        binding.loginForm.isVisible = session == null
        binding.login.isEnabled = !busy
        binding.vehiclesForm.isVisible = picking
        binding.vehicles.isVisible = matching.isNotEmpty()
        binding.empty.isVisible = picking && !busy && matching.isEmpty() && loadedFor != null
        binding.empty.text = getString(if (vehicles.isEmpty()) R.string.no_vehicles else R.string.no_matches)
        binding.reload.isVisible = picking && !busy && loadedFor == null
        binding.activate.isVisible = driver && (
            (vehicle != null && route == null) || (route != null && !hasLocation())
        )
        binding.activate.isEnabled = !checkingPermissions
        binding.vehicleLabel.isVisible = !office && (route != null || vehicle != null)
        binding.vehicleLabel.text = route?.plate ?: vehicle?.toString()
        binding.officeForm.isVisible = office
        binding.enableSms.isVisible = office && !canReceiveSms
        binding.officeSummary.setText(if (canReceiveSms) R.string.office_ready else R.string.office_permission_needed)
        binding.switchAccount.isVisible = !busy && route == null && (office || picking)
        binding.progress.isVisible = busy
        val status = error.ifEmpty { if (office || session == null && route == null) prefs.officeEvent else prefs.event }
        binding.status.isVisible = status.isNotEmpty() && (!picking || error.isNotEmpty() || loadedFor != null)
        binding.status.text = status
    }

    private fun hasLocation() = has(Manifest.permission.ACCESS_COARSE_LOCATION) ||
        has(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun has(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun hideKeyboard() {
        val focus: View = currentFocus ?: return
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(focus.windowToken, 0)
        focus.clearFocus()
    }
}
