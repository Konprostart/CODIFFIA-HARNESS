package com.androidharness.app.ui.projects

import com.androidharness.app.data.apks.ApkStore
import com.androidharness.app.data.apks.ScriptApkBuild
import com.androidharness.app.data.apks.StoredApk
import com.androidharness.app.data.db.WorkProjectEntity
import com.androidharness.app.workspace.ChatWorkspaceSelection
import java.io.File

/**
 * Which projects can produce an APK, and which APKs belong to them.
 *
 * Both answers come from facts on disk and from the project's own saved workspace list, never
 * from the app's currently active workspace: pressing Build APK on a project while a different
 * workspace is active must still build that project, and must still list that project's APKs.
 */
internal object ApkActions {

    /**
     * True when [root] is the top of an Android Gradle build: `app/build.gradle.kts`
     * (or `build.gradle`, with or without the `.kts` suffix) inside the `app` module.
     *
     * A web or Node project has no such file, so it gets no Build APK button instead of one
     * that would run Gradle in a folder that cannot build an APK.
     */
    fun isAndroidGradleProject(root: File): Boolean {
        val module = File(root, "app")
        return if (module.isDirectory) {
            listOf("build.gradle.kts", "build.gradle").any { File(module, it).isFile }
        } else {
            false
        }
    }

    /**
     * True when [root] is an Android project of any supported shape: a Gradle module, or a
     * Java project with an `AndroidManifest.xml` and its own `build-apk.sh`.
     *
     * Both shapes produce a real APK and both file it in the same store, so a project is not
     * left without a Build APK button just because it is not Gradle.
     */
    fun isAndroidProject(root: File): Boolean =
        isAndroidGradleProject(root) || ScriptApkBuild.isScriptProject(root)

    /** Every plain folder a work project's chats are granted, in grant order. */
    fun workspaceRoots(project: WorkProjectEntity, known: Map<String, File>): List<File> {
        val grants = runCatching { ChatWorkspaceSelection.decode(project.selectionJson).grants }
            .getOrDefault(emptyList())
        return grants.mapNotNull { known[it.projectId] }.distinct()
    }

    /**
     * The folder this project's APKs belong to.
     *
     * The APK store lives inside the project's own workspace folder, so the first granted
     * folder that is an Android Gradle project wins. A project whose grants are not plain
     * folders (a picked folder, an SSH host) gets null: there is no store to show.
     */
    fun apkRoot(project: WorkProjectEntity, known: Map<String, File>): File? =
        workspaceRoots(project, known).firstOrNull { isAndroidProject(it) }

    /**
     * APKs of one project, newest first, read only from that project's own store.
     *
     * Null when the project cannot build an APK at all, so the screen can stay silent; an
     * empty list when it can build but has not yet, so the screen can offer Build APK.
     */
    fun listApks(root: File?): List<StoredApk>? = root?.let { ApkStore(it).list() }
}
