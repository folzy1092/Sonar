package com.folzy.sonar.core.providers

/** Runs the short local commit, never a network call. Account sync supplies a session fence;
 * explicit local connections do not need a Sonar session. */
fun interface CredentialCommit {
    fun run(write: () -> Unit)

    companion object {
        val Direct = CredentialCommit { it() }
    }
}
