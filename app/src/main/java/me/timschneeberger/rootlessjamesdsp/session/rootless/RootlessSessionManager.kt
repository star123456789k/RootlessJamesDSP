package me.timschneeberger.rootlessjamesdsp.session.rootless

import android.content.*
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.session.dump.DumpManager
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionPolicyInfoDump
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.AudioFlingerServiceDumpUtils
import me.timschneeberger.rootlessjamesdsp.session.shared.BaseSessionManager


class RootlessSessionManager(context: Context) : BaseSessionManager(context)
{
    // Session database
    val sessionDatabase: RootlessSessionDatabase = RootlessSessionDatabase(context)
    // Session policy database
    val sessionPolicyDatabase: SessionRecordingPolicyManager = SessionRecordingPolicyManager(context)

    @Volatile
    private var pendingPolicyDump: ISessionPolicyInfoDump? = null

    override fun destroy()
    {
        super.destroy()
        pendingPolicyDump = null
        sessionDatabase.destroy()
        sessionPolicyDatabase.destroy()
    }

    fun setPaused(paused: Boolean) {
        if (sessionPaused == paused) return
        sessionPaused = paused
        if (paused) {
            pendingPolicyDump = null
            onCaptureSilenceChanged(false)
            sessionDatabase.setPaused(true)
        } else {
            sessionDatabase.setPaused(false)
        }
    }

    override fun prepareSupplementalDump(sessionDump: ISessionInfoDump?) {
        // Fetch audio_policy allowlist dump off the Main thread and only when
        // restricted-app exclusion is actually enabled.
        if (sessionDump is ISessionPolicyInfoDump ||
            !preferences.get<Boolean>(R.string.key_session_exclude_restricted)
        ) {
            pendingPolicyDump = null
            return
        }
        pendingPolicyDump = dumpManager.dumpCaptureAllowlistLog()
    }

    override fun handleSessionDump(sessionDump: ISessionInfoDump?) {
        if (sessionDump is ISessionPolicyInfoDump) {
            if (preferences.get<Boolean>(R.string.key_session_exclude_restricted)) {
                sessionPolicyDatabase.update(sessionDump)
            }
        } else {
            val supplemental = pendingPolicyDump
            pendingPolicyDump = null
            supplemental?.let { sessionPolicyDatabase.update(it) }
        }

        sessionDump?.let { sessionDatabase.update(it) }
    }

    override fun handleSessionRefs(rows: List<AudioFlingerServiceDumpUtils.Dataset>) {
        sessionDatabase.preAttachDeadSessions(rows)
    }

    override fun onDumpMethodChange(method: DumpManager.Method) {
        sessionDatabase.clearSessions()
        sessionPolicyDatabase.clearSessions()
        super.onDumpMethodChange(method)
    }
}