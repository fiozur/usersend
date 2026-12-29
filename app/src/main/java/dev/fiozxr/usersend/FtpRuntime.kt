package dev.fiozxr.usersend

import dev.fiozxr.usersend.server.FtpAuth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process-wide state for the on-demand FTP server, observed by the FTP UI. */
object FtpRuntime {

    data class FtpInfo(
        val running: Boolean = false,
        val ip: String? = null,
        val port: Int = 0,
        val rootPath: String = "",
        val fullAccess: Boolean = false,
        /** Challenge, pending approvals, connected clients and activity. */
        val auth: FtpAuth? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(FtpInfo())
    val state: StateFlow<FtpInfo> = _state.asStateFlow()

    fun update(transform: (FtpInfo) -> FtpInfo) {
        _state.value = transform(_state.value)
    }
}
