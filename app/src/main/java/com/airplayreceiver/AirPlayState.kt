package com.airplayreceiver

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object AirPlayState {

    enum class Status {
        IDLE, STARTING, ADVERTISING, CONNECTED, MIRRORING, ERROR
    }

    private val _status = MutableStateFlow(Status.IDLE)
    val status: StateFlow<Status> = _status

    private val _deviceName = MutableStateFlow("AirPlay Receiver")
    val deviceName: StateFlow<String> = _deviceName

    private val _connectedClient = MutableStateFlow<String?>(null)
    val connectedClient: StateFlow<String?> = _connectedClient

    private val _ipAddress = MutableStateFlow<String?>(null)
    val ipAddress: StateFlow<String?> = _ipAddress

    private val _port = MutableStateFlow<Int?>(null)
    val port: StateFlow<Int?> = _port

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage

    private val _videoSize = MutableStateFlow<Pair<Int, Int>?>(null)
    val videoSize: StateFlow<Pair<Int, Int>?> = _videoSize

    fun updateStatus(s: Status) { _status.value = s }
    fun updateDeviceName(n: String) { _deviceName.value = n }
    fun updateConnectedClient(c: String?) { _connectedClient.value = c }
    fun updateIpAddress(ip: String?) { _ipAddress.value = ip }
    fun updatePort(p: Int?) { _port.value = p }
    fun updateVideoSize(w: Int, h: Int) { _videoSize.value = w to h }
    fun updateError(msg: String?) { _errorMessage.value = msg; if (msg != null) _status.value = Status.ERROR }

    fun reset() {
        _status.value = Status.IDLE
        _connectedClient.value = null
        _errorMessage.value = null
        _port.value = null
        _videoSize.value = null
    }
}
