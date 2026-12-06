package com.androidharness.app.tools

import com.androidharness.app.data.env.ExecutionTier

/**
 * What mode `etc/gitconfig` must have, and why it is not a single number.
 *
 * The file is the app's own, and in app-private storage two tiers read it:
 *
 *  - the app-UID tier opens it as the app itself, so the owner bits are all it uses;
 *  - the privileged tier (Shizuku or Wireless ADB) runs as the `shell` Android user,
 *    a *different* uid, which reaches the same deployment under /data/local/tmp. For
 *    that uid the file is group/other, so it needs read permission there or git dies
 *    with "unable to access '…/etc/gitconfig': Permission denied" before doing any
 *    work.
 *
 * The global config therefore never carries a bearer credential directly: HTTPS
 * authentication is a URL rewrite whose token lives inside the file, and the file is
 * 0600 in the app copy but 0644 in the deployed copy. That is the state the build
 * has shipped since 1.x, and narrowing the deployed copy without changing the
 * deployment model would break every git command for Shizuku users.
 *
 * [requiredMode] states that decision explicitly, so a doctor check and a test agree
 * on it, and so any future change has to change this one place on purpose.
 */
object GitConfigPermissions {

    /** Mode of the app's own copy, which only this uid reads. */
    const val APP_COPY_MODE = "600"

    /** Mode of the copy the privileged tier reads as the shell uid. */
    const val DEPLOYED_COPY_MODE = "644"

    /**
     * The mode the given tier must see.
     *
     * [carriesSecret] forces the app copy to stay private even in the privileged
     * tier: a config that embeds a token for one host must not become readable by
     * more than the deployed copy already requires, and this returns the strict value
     * when the caller asked for it. The deployed copy keeps its historic mode, which
     * is a known, documented boundary rather than something this task changes.
     */
    fun requiredMode(tier: ExecutionTier, carriesSecret: Boolean = false): String = when {
        carriesSecret -> APP_COPY_MODE
        tier == ExecutionTier.APP_LINUX || tier == ExecutionTier.TOYBOX -> APP_COPY_MODE
        else -> DEPLOYED_COPY_MODE
    }

    /**
     * The rule, stated once: the privileged tier must be able to read the deployed
     * copy, and the app's own copy must stay owner-only.
     */
    fun privilegedTierCanRead(mode: String): Boolean {
        // The shell uid is group or other, depending on how the deployed copy is
        // owned: either bit grants the read git needs.
        if (mode.length != 3 || !mode.all { it in '0'..'7' }) return false
        val group = mode[1]
        val other = mode[2]
        return group in "4567" || other in "4567"
    }

    fun appCopyIsPrivate(mode: String): Boolean = mode == APP_COPY_MODE

    /** Human-readable verdict for doctor and the settings page. */
    fun verdict(tier: ExecutionTier, observed: String?): String = when {
        observed == null -> "mode unknown from this tier"
        tier == ExecutionTier.APP_LINUX || tier == ExecutionTier.TOYBOX ->
            if (appCopyIsPrivate(observed)) "app copy is 0600, as required" else "app copy is $observed; should be 0600"
        else -> if (privilegedTierCanRead(observed)) {
            "deployed copy is $observed; the privileged tier can read it, so git works there"
        } else {
            "deployed copy is $observed; the privileged tier cannot read it, so git fails with Permission denied"
        }
    }
}
