package com.intogithub

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import android.util.Base64
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * InToGitHub - Android GitHub manager.
 * GitHub REST API calls are made off the UI thread. Credentials are encrypted
 * with an Android Keystore AES/GCM key and are never written to plain preferences.
 */
class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var root: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private var token: String = ""
    private var repos = JSONArray()
    private var selectedRepo: JSONObject? = null
    // Keep repository selections when navigating between tabs.
    private val selectedRepoNames = linkedSetOf<String>()
    private var currentPath = ""
    private var currentBranch = "main"
    private var branches = JSONArray()
    private val pending = mutableListOf<PendingChange>()
    private var importTargetRepo: JSONObject? = null
    private var importTargetPath = ""
    private val pickImport = 4101
    private val pickSave = 4102
    private val pickMultiUpload = 4103
    private val pendingExternalUris = mutableListOf<Uri>()

    data class PendingChange(val path: String, val content: ByteArray?, val message: String, val delete: Boolean = false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        token = SecureStore.read(this)
        buildShell()
        collectIncomingUris(intent)
        if (token.isNotBlank()) loadUser()
        else showAccount()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        collectIncomingUris(intent)
        if (token.isNotBlank()) {
            if (repos.length() > 0) promptExternalRepository()
            else fetchRepos()
        } else showAccount()
    }

    private fun collectIncomingUris(incoming: Intent?) {
        if (incoming == null) return
        val found = linkedSetOf<Uri>()
        when (incoming.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val stream = incoming.extras?.get(Intent.EXTRA_STREAM) as? Uri
                if (stream != null) found.add(stream)
                incoming.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { found.add(it) }
                }
                if (found.isEmpty()) incoming.data?.let { found.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                incoming.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { found.add(it) }
                }
                if (found.isEmpty()) {
                    @Suppress("DEPRECATION")
                    val streams = incoming.extras?.getParcelableArrayList<Uri>(Intent.EXTRA_STREAM)
                    streams?.let { found.addAll(it) }
                }
            }
            Intent.ACTION_VIEW -> incoming.data?.let { found.add(it) }
        }
        if (found.isNotEmpty()) {
            pendingExternalUris.addAll(found)
            status.text = "${pendingExternalUris.size} external file(s) received. Choose a GitHub repository."
        }
    }

    private fun buildShell() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 10, 12, 8)
            setBackgroundColor(0xFFF5F7FA.toInt())
        }
        val header = TextView(this).apply {
            text = "InToGitHub"
            textSize = 25f
            setTextColor(0xFF172B4D.toInt())
            gravity = Gravity.CENTER
            setPadding(4, 8, 4, 8)
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2))
        status = TextView(this).apply {
            text = "Not connected"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(0xFF526477.toInt())
            setPadding(4, 4, 4, 10)
        }
        root.addView(status)
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Account", "Repos", "Project", "Git").forEach { label ->
            nav.addView(Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 12f
                setOnClickListener { when (label) {
                    "Account" -> showAccount()
                    "Repos" -> showRepositories()
                    "Project" -> showProject()
                    "Git" -> showGit()
                } }
            }, LinearLayout.LayoutParams(0, 46, 1f))
        }
        root.addView(nav)
        val scroll = ScrollView(this)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4, 8, 4, 24)
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun clear(title: String) {
        body.removeAllViews()
        heading(title)
    }

    private fun heading(text: String) {
        body.addView(TextView(this).apply {
            this.text = text
            textSize = 18f
            setTextColor(0xFF17365D.toInt())
            setPadding(4, 12, 4, 8)
        })
    }

    private fun label(text: String) {
        body.addView(TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(0xFF425466.toInt())
            setPadding(4, 8, 4, 3)
        })
    }

    private fun button(text: String, action: () -> Unit) {
        body.addView(Button(this).apply {
            this.text = text
            isAllCaps = false
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 4 })
    }

    private fun field(hint: String, value: String = ""): EditText {
        val e = EditText(this).apply {
            this.hint = hint
            setSingleLine(true)
            textSize = 14f
            if (value.isNotEmpty()) setText(value)
        }
        body.addView(e, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 5 })
        return e
    }

    private fun runTask(message: String, task: () -> Unit) {
        status.text = message
        worker.execute {
            try { task() } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                val hint = if (e is SecurityException || detail.contains("Permission denied", true)) {
                    " Check that this newly built APK is installed and that INTERNET permission is present in the merged manifest."
                } else ""
                runOnUiThread { status.text = "Error: $detail$hint" }
            }
        }
    }

    private fun done(message: String, action: (() -> Unit)? = null) {
        runOnUiThread {
            status.text = message
            action?.invoke()
        }
    }

    // ---------------- Account / authentication ----------------

    private fun showAccount() {
        clear("GitHub account")
        label(if (token.isBlank()) "Connect your GitHub account to manage repositories." else "A credential is stored securely on this device.")
        if (token.isNotBlank()) {
            button("Check connection") { loadUser() }
            button("Sign out") {
                AlertDialog.Builder(this).setTitle("Sign out")
                    .setMessage("Remove the saved GitHub credential from this device?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Sign out") { _, _ ->
                        SecureStore.clear(this); token = ""; selectedRepo = null
                        status.text = "Signed out"; showAccount()
                    }.show()
            }
        }
        label("Sign in with Personal Access Token")
        val pat = field("Paste GitHub token (fine-grained or classic)")
        button("Connect with token") {
            val value = pat.text.toString().trim()
            if (value.isBlank()) toast("Enter a token first")
            else {
                token = value
                runTask("Verifying GitHub token…") {
                    val user = api("GET", "/user")
                    SecureStore.write(this, token)
                    done("Connected as @${user.optString("login")}") { showRepositories() }
                }
            }
        }
        label("OAuth Device Flow")
        val client = field("GitHub OAuth App Client ID")
        button("Start OAuth sign-in") {
            val id = client.text.toString().trim()
            if (id.isBlank()) toast("An OAuth App Client ID is required")
            else startDeviceFlow(id)
        }
        label("To use OAuth, create a GitHub OAuth App and enable Device Flow. The Client ID is not a password. Alternatively, use a token with the minimum required repository permissions.")
        button("Open GitHub registration") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/signup")))
        }
    }

    private fun startDeviceFlow(clientId: String) {
        runTask("Requesting GitHub device code…") {
            val data = postForm("https://github.com/login/device/code",
                mapOf("client_id" to clientId, "scope" to "repo delete_repo read:user"))
            val device = data["device_code"] ?: error("GitHub did not return a device code")
            val userCode = data["user_code"] ?: error("GitHub did not return a user code")
            val verify = data["verification_uri"] ?: "https://github.com/login/device"
            val interval = (data["interval"]?.toLongOrNull() ?: 5L) * 1000L
            done("Device code ready") {
                AlertDialog.Builder(this).setTitle("Authorize InToGitHub")
                    .setMessage("1. Open: $verify\n2. Enter this code:\n\n$userCode\n\nAfter authorizing, return here and tap Continue.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Continue") { _, _ -> pollDeviceToken(clientId, device, interval) }
                    .setNeutralButton("Open page") { _, _ ->
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(verify)))
                        pollDeviceToken(clientId, device, interval)
                    }.show()
            }
        }
    }

    private fun pollDeviceToken(clientId: String, deviceCode: String, interval: Long) {
        runTask("Waiting for GitHub authorization…") {
            repeat(60) {
                Thread.sleep(interval.coerceAtLeast(3000))
                val result = postForm("https://github.com/login/oauth/access_token",
                    mapOf("client_id" to clientId, "device_code" to deviceCode, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"))
                val access = result["access_token"]
                if (!access.isNullOrBlank()) {
                    token = access
                    val user = api("GET", "/user")
                    SecureStore.write(this, token)
                    done("Connected as @${user.optString("login")}") { showRepositories() }
                    return@runTask
                }
                if (result["error"] == "access_denied" || result["error"] == "expired_token")
                    error(result["error_description"] ?: result["error"]!!)
            }
            error("Authorization timed out. Start again.")
        }
    }

    private fun loadUser() {
        if (token.isBlank()) { showAccount(); return }
        runTask("Checking GitHub account…") {
            val u = api("GET", "/user")
            done("Connected: @${u.optString("login")}") {
                showRepositories()
                if (pendingExternalUris.isNotEmpty() && repos.length() > 0) promptExternalRepository()
            }
        }
    }

    // ---------------- Repositories ----------------

    private fun showRepositories() {
        if (!requireAuth()) return
        clear("Repositories")
        val search = field("Search repositories by name or description")
        button("Search") { renderRepos(search.text.toString()) }
        button("Refresh repositories") { fetchRepos() }
        button("Create repository") { createRepoDialog() }
        button("Select all repositories") {
            for (i in 0 until repos.length()) selectedRepoNames.add(repos.getJSONObject(i).optString("full_name"))
            renderRepos(search.text.toString())
            toast("${selectedRepoNames.size} repositories selected")
        }
        button("Clear selection") {
            selectedRepoNames.clear()
            renderRepos(search.text.toString())
            toast("Repository selection cleared")
        }
        button("Delete selected repositories") { deleteSelectedRepos() }
        renderRepos("")
        if (repos.length() == 0) fetchRepos()
    }

    private fun fetchRepos() {
        runTask("Loading repositories…") {
            val all = JSONArray()
            var page = 1
            while (page <= 10) {
                val batch = apiArray("GET", "/user/repos?per_page=100&page=$page&sort=updated&affiliation=owner,collaborator,organization_member")
                if (batch.length() == 0) break
                for (i in 0 until batch.length()) all.put(batch.getJSONObject(i))
                if (batch.length() < 100) break
                page++
            }
            repos = all
            val availableNames = (0 until all.length()).map { all.getJSONObject(it).optString("full_name") }.toSet()
            selectedRepoNames.retainAll(availableNames)
            done("${all.length()} repositories loaded") {
                renderRepos("")
                if (pendingExternalUris.isNotEmpty()) promptExternalRepository()
            }
        }
    }

    private fun renderRepos(query: String) {
        if (!::body.isInitialized) return
        // Keep search controls and action buttons; remove prior repository rows.
        for (i in body.childCount - 1 downTo 0) {
            val v = body.getChildAt(i)
            if (v.tag == "repo_row" || v.tag == "repo_check") body.removeViewAt(i)
        }
        val q = query.trim().lowercase()
        var shown = 0
        for (i in 0 until repos.length()) {
            val r = repos.getJSONObject(i)
            val full = r.optString("full_name")
            val desc = r.optString("description")
            if (q.isNotEmpty() && !full.lowercase().contains(q) && !desc.lowercase().contains(q)) continue
            shown++
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(4, 5, 4, 5)
                tag = "repo_row"
            }
            val check = CheckBox(this).apply {
                tag = "repo_check"
                isChecked = selectedRepoNames.contains(full)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedRepoNames.add(full) else selectedRepoNames.remove(full)
                }
            }
            row.addView(check, LinearLayout.LayoutParams(42, -2))
            val info = TextView(this).apply {
                text = "$full  ${if (r.optBoolean("private")) "🔒 Private" else "Public"}\n${desc}"
                textSize = 13f
                setTextColor(0xFF243B53.toInt())
                setPadding(4, 8, 4, 8)
                setOnClickListener { selectedRepo = r; currentBranch = r.optString("default_branch", "main"); currentPath = ""; showProject() }
            }
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            val open = Button(this).apply {
                text = "Open"
                isAllCaps = false
                setOnClickListener { selectedRepo = r; currentBranch = r.optString("default_branch", "main"); currentPath = ""; showProject() }
            }
            row.addView(open)
            body.addView(row)
        }
        label("Showing $shown of ${repos.length()} loaded repositories.")
    }

    private fun deleteSelectedRepos() {
        val selected = (0 until repos.length()).map { repos.getJSONObject(it) }
            .filter { selectedRepoNames.contains(it.optString("full_name")) }
        if (selected.isEmpty()) { toast("Select at least one repository in Repositories first"); return }
        val names = selected.joinToString("\n") { it.optString("full_name") }
        AlertDialog.Builder(this).setTitle("Permanently delete ${selected.size} repositories?")
            .setMessage("This cannot be undone. The following repositories will be deleted:\n\n$names\n\nType DELETE in the next confirmation.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ ->
                val input = EditText(this).apply { hint = "Type DELETE" }
                AlertDialog.Builder(this).setTitle("Final confirmation").setMessage("Enter DELETE to permanently remove these repositories.")
                    .setView(input).setNegativeButton("Cancel", null)
                    .setPositiveButton("Delete") { _, _ ->
                        if (input.text.toString() != "DELETE") toast("Confirmation did not match")
                        else {
                            // Keep final confirmation and any email/security challenge on GitHub.
                            // Never collect or store GitHub verification codes in this app.
                            val target = selected.first()
                            val fullName = target.optString("full_name")
                            status.text = "Opening official GitHub deletion page for $fullName"
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/$fullName/settings")))
                            toast("Delete on GitHub, then return, refresh repositories, and repeat for the next selected repository.")
                        }
                    }.show()
            }.show()
    }

    private fun createRepoDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 8, 24, 4) }
        val name = EditText(this).apply { hint = "Repository name" }
        val desc = EditText(this).apply { hint = "Description (optional)" }
        val isPrivate = CheckBox(this).apply { text = "Private repository"; isChecked = true }
        box.addView(name); box.addView(desc); box.addView(isPrivate)
        AlertDialog.Builder(this).setTitle("Create repository").setView(box)
            .setNegativeButton("Cancel", null).setPositiveButton("Create") { _, _ ->
                if (name.text.isBlank()) toast("Repository name is required")
                else runTask("Creating repository…") {
                    val data = JSONObject().put("name", name.text.toString().trim())
                        .put("description", desc.text.toString()).put("private", isPrivate.isChecked)
                        .put("auto_init", true)
                    api("POST", "/user/repos", data)
                    done("Repository created") { fetchRepos() }
                }
            }.show()
    }

    // ---------------- Project / files ----------------

    private fun showProject() {
        val repo = selectedRepo
        if (repo == null) { clear("Project & files"); label("Choose a repository from the Repos tab first."); button("Open repositories") { showRepositories() }; return }
        clear("Project: ${repo.optString("full_name")}")
        button("Open repository / choose another") { showRepositories() }
        label("Branch: $currentBranch")
        val projectSearch = field("Search project (repository name)")
        button("Search projects") {
            val q = projectSearch.text.toString().trim()
            if (q.isNotBlank()) {
                selectedRepo = null
                showRepositories()
                renderRepos(q)
                status.text = "Project search: $q"
            }
        }
        val folderSearch = field("Search folders in current location")
        button("Search folders") { loadContents(currentPath, folderSearch.text.toString()) }
        val fileSearch = field("Search files in current location")
        button("Search files") { loadContents(currentPath, fileSearch.text.toString()) }
        button("Change branch") { chooseBranch() }
        button("Refresh folder") { loadContents(currentPath) }
        button("Up one folder") {
            currentPath = currentPath.substringBeforeLast("/", "")
            loadContents(currentPath)
        }
        button("Import project / folder from device") { importTargetRepo = repo; importTargetPath = currentPath; chooseImport() }
        button("Upload files (select multiple)") { chooseMultipleFiles() }
        button("Create folder") { createFolderDialog() }
        button("Add file") { addFileDialog() }
        button("Save project / folder to device") { downloadFolderDialog() }
        button("Commit pending changes (${pending.size})") { pushPending() }
        label(if (currentPath.isBlank()) "/" else "/$currentPath")
        loadContents(currentPath)
    }

    private fun loadContents(path: String, query: String = "") {
        val repo = selectedRepo ?: return
        runTask("Loading ${if (path.isBlank()) "project root" else path}…") {
            val endpoint = "/repos/${repo.optString("full_name")}/contents/${encodePath(path)}?ref=${enc(currentBranch)}"
            val data = apiAny("GET", endpoint)
            val items = if (data is JSONArray) data else JSONArray().put(data)
            done("Loaded ${items.length()} entries") {
                // Rebuild content rows under the persistent project controls.
                for (i in body.childCount - 1 downTo 0) if (body.getChildAt(i).tag == "content_row") body.removeViewAt(i)
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    val name = item.optString("name")
                    val p = item.optString("path")
                    if (query.isNotBlank() && !name.contains(query, true)) continue
                    val type = item.optString("type")
                    val icon = when {
                        type == "dir" -> "📁"
                        name.endsWith(".kt") || name.endsWith(".java") -> "🧩"
                        name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".webp") -> "🖼"
                        name.endsWith(".md") || name.endsWith(".txt") -> "📄"
                        name.endsWith(".xml") || name.endsWith(".json") -> "⚙"
                        else -> "📦"
                    }
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; tag = "content_row" }
                    val open = Button(this).apply {
                        text = "$icon $name"
                        isAllCaps = false
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        setOnClickListener {
                            if (type == "dir") { currentPath = p; loadContents(p) }
                            else fileActions(item)
                        }
                    }
                    row.addView(open, LinearLayout.LayoutParams(0, -2, 1f))
                    val more = Button(this).apply {
                        text = "⋮"; isAllCaps = false
                        setOnClickListener { fileActions(item) }
                    }
                    row.addView(more)
                    body.addView(row)
                }
            }
        }
    }

    private fun fileActions(item: JSONObject) {
        val path = item.optString("path")
        val isDir = item.optString("type") == "dir"
        val choices = if (isDir) arrayOf("Open folder", "Download folder", "Rename", "Delete") else arrayOf("View / download", "Replace", "Rename", "Move", "Delete")
        AlertDialog.Builder(this).setTitle(item.optString("name")).setItems(choices) { _, which ->
            when (choices[which]) {
                "Open folder" -> { currentPath = path; loadContents(path) }
                "Download folder" -> downloadFolder(path)
                "View / download" -> downloadFile(path)
                "Replace" -> replaceFileDialog(path)
                "Rename" -> renamePathDialog(path, isDir)
                "Move" -> movePathDialog(path)
                "Delete" -> deletePath(path, isDir)
            }
        }.show()
    }

    private fun addFileDialog() {
        val name = EditText(this).apply { hint = "File name (example.txt)" }
        val content = EditText(this).apply { hint = "File content"; minLines = 4; gravity = Gravity.TOP }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20, 4, 20, 4); addView(name); addView(content) }
        AlertDialog.Builder(this).setTitle("Add file").setView(box)
            .setNegativeButton("Cancel", null).setPositiveButton("Save") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isBlank() || n.contains("/")) toast("Enter a simple file name")
                else queueOrPush(currentPath.let { if (it.isBlank()) n else "$it/$n" }, content.text.toString().toByteArray(), "Add $n")
            }.show()
    }

    private fun replaceFileDialog(path: String) {
        val content = EditText(this).apply { hint = "New file content"; minLines = 5; gravity = Gravity.TOP }
        AlertDialog.Builder(this).setTitle("Replace ${path.substringAfterLast("/")}")
            .setView(content).setNegativeButton("Cancel", null).setPositiveButton("Replace") { _, _ ->
                queueOrPush(path, content.text.toString().toByteArray(), "Replace $path")
            }.show()
    }

    private fun createFolderDialog() {
        val name = EditText(this).apply { hint = "Folder name" }
        AlertDialog.Builder(this).setTitle("Create folder").setMessage("GitHub represents folders through files. A .gitkeep file will be added.")
            .setView(name).setNegativeButton("Cancel", null).setPositiveButton("Create") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isBlank() || n.contains("/")) toast("Enter a simple folder name")
                else {
                    val p = if (currentPath.isBlank()) "$n/.gitkeep" else "$currentPath/$n/.gitkeep"
                    queueOrPush(p, ByteArray(0), "Create folder $n")
                }
            }.show()
    }

    private fun renamePathDialog(path: String, directory: Boolean) {
        val input = EditText(this).apply { setText(path.substringAfterLast("/")); hint = "New name" }
        AlertDialog.Builder(this).setTitle("Rename").setView(input).setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isBlank() || newName.contains("/")) toast("Invalid name")
                else runTask("Preparing rename…") {
                    if (directory) {
                        val children = apiArray("GET", "/repos/${selectedRepo!!.optString("full_name")}/contents/${encodePath(path)}?ref=${enc(currentBranch)}")
                        val base = path.substringBeforeLast("/", "")
                        for (i in 0 until children.length()) {
                            val child = children.getJSONObject(i)
                            if (child.optString("type") == "file") {
                                val old = child.optString("path")
                                val newPath = (if (base.isBlank()) newName else "$base/$newName") + "/" + old.substringAfterLast("/")
                                val bytes = getContent(old)
                                queue.add(PendingChange(newPath, bytes, "Rename $old"))
                                queue.add(PendingChange(old, null, "Remove old $old", true))
                            }
                        }
                    } else {
                        val base = path.substringBeforeLast("/", "")
                        val newPath = if (base.isBlank()) newName else "$base/$newName"
                        val bytes = getContent(path)
                        queue.add(PendingChange(newPath, bytes, "Rename $path"))
                        queue.add(PendingChange(path, null, "Remove old $path", true))
                    }
                    done("Rename queued for commit") { showProject() }
                }
            }.show()
    }

    private fun movePathDialog(path: String) {
        val dest = EditText(this).apply { hint = "Destination folder (relative path)" }
        AlertDialog.Builder(this).setTitle("Move file").setView(dest).setNegativeButton("Cancel", null)
            .setPositiveButton("Move") { _, _ ->
                val folder = dest.text.toString().trim().trim('/')
                val newPath = if (folder.isBlank()) path.substringAfterLast("/") else "$folder/${path.substringAfterLast("/")}"
                runTask("Preparing move…") {
                    val bytes = getContent(path)
                    queue.add(PendingChange(newPath, bytes, "Move $path"))
                    queue.add(PendingChange(path, null, "Remove old $path", true))
                    done("Move queued for commit") { showProject() }
                }
            }.show()
    }

    private fun deletePath(path: String, directory: Boolean) {
        AlertDialog.Builder(this).setTitle("Delete ${if (directory) "folder" else "file"}?")
            .setMessage("This change will be committed to the selected branch.")
            .setNegativeButton("Cancel", null).setPositiveButton("Continue") { _, _ ->
                runTask("Preparing deletion…") {
                    if (directory) {
                        val children = apiArray("GET", "/repos/${selectedRepo!!.optString("full_name")}/contents/${encodePath(path)}?ref=${enc(currentBranch)}")
                        for (i in 0 until children.length()) {
                            val child = children.getJSONObject(i)
                            if (child.optString("type") == "file") queue.add(PendingChange(child.optString("path"), null, "Delete ${child.optString("path")}", true))
                        }
                    } else queue.add(PendingChange(path, null, "Delete $path", true))
                    done("Deletion queued. Review and Push from Git tab.") { showProject() }
                }
            }.show()
    }

    private fun queueOrPush(path: String, bytes: ByteArray, message: String) {
        queue.add(PendingChange(path, bytes, message))
        status.text = "Queued: $path. Use Git > Push to commit."
        toast("Change queued")
    }

    private fun pushPending() {
        val repo = selectedRepo ?: return
        if (queue.isEmpty()) { toast("No pending changes"); return }
        val snapshot = queue.toList()
        AlertDialog.Builder(this).setTitle("Commit ${snapshot.size} changes?")
            .setMessage(snapshot.joinToString("\n") { (if (it.delete) "DELETE " else "WRITE ") + it.path })
            .setNegativeButton("Cancel", null).setPositiveButton("Push") { _, _ ->
                runTask("Pushing ${snapshot.size} changes…") {
                    snapshot.forEach { change ->
                        val endpoint = "/repos/${repo.optString("full_name")}/contents/${encodePath(change.path)}"
                        val existingSha = if (change.delete) getSha(change.path) else getShaOrNull(change.path)
                        val payload = JSONObject().put("message", change.message).put("branch", currentBranch)
                        if (change.delete) {
                            payload.put("sha", existingSha ?: error("Cannot find file ${change.path}"))
                            api("DELETE", endpoint, payload)
                        } else {
                            payload.put("content", Base64.encodeToString(change.content ?: ByteArray(0), Base64.NO_WRAP))
                            if (existingSha != null) payload.put("sha", existingSha)
                            api("PUT", endpoint, payload)
                        }
                    }
                    queue.removeAll(snapshot.toSet())
                    done("Changes pushed successfully") { showProject() }
                }
            }.show()
    }

    // ---------------- Import / download ----------------

    private fun chooseMultipleFiles() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, pickMultiUpload)
    }

    private fun importSelectedFiles(uris: List<Uri>, basePath: String) {
        if (uris.isEmpty()) return
        runTask("Reading ${uris.size} selected file(s)…") {
            var count = 0
            uris.forEach { uri ->
                val name = displayName(uri).replace("/", "_").ifBlank { "upload_${count + 1}" }
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Cannot read $name")
                val path = if (basePath.isBlank()) name else "$basePath/$name"
                queue.add(PendingChange(path, bytes, "Upload $path"))
                count++
            }
            done("$count file(s) queued. Review in Git, then Push.") { showProject() }
        }
    }

    private fun displayName(uri: Uri): String {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "upload"
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(0) ?: name
        }
        return name
    }

    private fun promptExternalRepository() {
        if (pendingExternalUris.isEmpty()) return
        if (repos.length() == 0) { fetchRepos(); return }
        val names = Array(repos.length()) { i ->
            val r = repos.getJSONObject(i)
            "${r.optString("full_name")}  ${if (r.optBoolean("private")) "🔒 Private" else "Public"}"
        }
        AlertDialog.Builder(this).setTitle("Choose repository for ${pendingExternalUris.size} file(s)")
            .setItems(names) { _, which ->
                val repo = repos.getJSONObject(which)
                selectedRepo = repo
                currentBranch = repo.optString("default_branch", "main")
                currentPath = ""
                val uris = pendingExternalUris.toList()
                pendingExternalUris.clear()
                importSelectedFiles(uris, currentPath)
            }
            .setNegativeButton("Cancel") { _, _ ->
                toast("Files are not uploaded. You can open Repos and retry sharing them.")
            }.show()
    }

    private fun chooseImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        startActivityForResult(intent, pickImport)
    }

    @Deprecated("Legacy result callback retained for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        if (requestCode == pickMultiUpload) {
            val selected = linkedSetOf<Uri>()
            data.data?.let { selected.add(it) }
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) selected.add(clip.getItemAt(i).uri)
            }
            if (selected.isNotEmpty()) importSelectedFiles(selected.toList(), currentPath)
            else toast("No files selected")
            return
        }
        val uri = data.data ?: return
        if (requestCode == pickImport) {
            contentResolver.takePersistableUriPermission(uri, data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
            importTree(uri, importTargetPath)
        } else if (requestCode == pickSave) {
            val bytes = pendingDownload
            pendingDownload = null
            if (bytes != null) {
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    toast("File saved successfully")
                } catch (e: Exception) { toast("Save failed: ${e.message}") }
            } else {
                val files = folderExportFiles
                folderExportFiles = null
                if (files != null) {
                    try {
                        contentResolver.takePersistableUriPermission(uri, data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                        val rootId = android.provider.DocumentsContract.getTreeDocumentId(uri)
                        val rootDoc = android.provider.DocumentsContract.buildDocumentUriUsingTree(uri, rootId)
                        files.forEach { (path, content) ->
                            var parent = rootDoc
                            val segments = path.split("/")
                            for (dir in segments.dropLast(1)) {
                                val parentId = android.provider.DocumentsContract.getDocumentId(parent)
                                val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(uri, parentId)
                                var found: Uri? = null
                                contentResolver.query(children, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                                    while (c.moveToNext()) if (c.getString(1) == dir) found = android.provider.DocumentsContract.buildDocumentUriUsingTree(uri, c.getString(0))
                                }
                                parent = found ?: android.provider.DocumentsContract.createDocument(contentResolver, parent, android.provider.DocumentsContract.Document.MIME_TYPE_DIR, dir)!!
                            }
                            val mime = "application/octet-stream"
                            val created = android.provider.DocumentsContract.createDocument(contentResolver, parent, mime, segments.last())!!
                            contentResolver.openOutputStream(created)?.use { it.write(content) }
                        }
                        toast("${files.size} files exported")
                    } catch (e: Exception) { toast("Folder export failed: ${e.message}") }
                } else toast("No export data")
            }
        }
    }

    private fun importTree(tree: Uri, basePath: String) {
        val repo = importTargetRepo ?: return
        runTask("Importing project…") {
            val rootDoc = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,
                android.provider.DocumentsContract.getTreeDocumentId(tree))
            val count = importDocument(rootDoc, tree, basePath, repo.optString("full_name"))
            done("$count files queued. Review from Git tab, then Push.") { showProject() }
        }
    }

    private fun importDocument(doc: Uri, tree: Uri, base: String, repo: String): Int {
        val id = android.provider.DocumentsContract.getDocumentId(doc)
        val cursor = contentResolver.query(doc, arrayOf(
            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
        ), null, null, null) ?: return 0
        var name = "imported"
        var mime = ""
        cursor.use { if (it.moveToFirst()) { name = it.getString(0); mime = it.getString(1) } }
        var total = 0
        if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) {
            val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            contentResolver.query(children, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val child = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                    total += importDocument(child, tree, if (base.isBlank()) name else "$base/$name", repo)
                }
            }
        } else {
            val bytes = contentResolver.openInputStream(doc)?.use { it.readBytes() } ?: ByteArray(0)
            val path = if (base.isBlank()) name else "$base/$name"
            queue.add(PendingChange(path, bytes, "Import $path"))
            total++
        }
        return total
    }

    private fun downloadFile(path: String) {
        runTask("Downloading $path…") {
            val bytes = getContent(path)
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                type = "application/octet-stream"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_TITLE, path.substringAfterLast("/"))
            }
            runOnUiThread { pendingDownload = bytes; startActivityForResult(intent, pickSave) }
        }
    }

    private var pendingDownload: ByteArray? = null
    private var folderExportFiles: List<Pair<String, ByteArray>>? = null

    private fun downloadFolderDialog() {
        val path = EditText(this).apply { setText(currentPath); hint = "Folder path (blank = project root)" }
        AlertDialog.Builder(this).setTitle("Download folder").setView(path)
            .setNegativeButton("Cancel", null).setPositiveButton("Download") { _, _ -> downloadFolder(path.text.toString().trim()) }.show()
    }

    private fun downloadFolder(path: String) {
        val repo = selectedRepo ?: return
        runTask("Preparing folder export…") {
            val files = mutableListOf<Pair<String, ByteArray>>()
            collectFiles(repo.optString("full_name"), path, files)
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            runOnUiThread {
                folderExportFiles = files
                startActivityForResult(intent, pickSave)
                status.text = "${files.size} files ready. Choose a destination folder."
            }
        }
    }

    private fun collectFiles(repo: String, path: String, out: MutableList<Pair<String, ByteArray>>) {
        val data = apiAny("GET", "/repos/$repo/contents/${encodePath(path)}?ref=${enc(currentBranch)}")
        val arr = if (data is JSONArray) data else JSONArray().put(data)
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            if (item.optString("type") == "dir") collectFiles(repo, item.optString("path"), out)
            else out.add(item.optString("path") to getContent(item.optString("path")))
        }
    }

    // ---------------- Git operations ----------------

    private fun showGit() {
        clear("Git operations")
        val repo = selectedRepo
        if (repo == null) { label("Select a repository first."); button("Repositories") { showRepositories() }; return }
        label("Repository: ${repo.optString("full_name")}")
        label("Branch: $currentBranch · Pending changes: ${queue.size}")
        button("Config") { showConfig() }
        button("Pull") { pull(false) }
        button("Pull  ☑ Force Pull") { confirmForcePull() }
        button("All to stage") {
            status.text = "${queue.size} changes are staged for the next commit."
            toast("${queue.size} pending changes")
        }
        button("Push") { pushPending() }
        button("Create Remote") { createRepoDialog() }
        button("Delete Remote") { confirmDeleteRemote() }
        button("Delete") { deleteSelectedRepos() }
        button("History / Commits") { showHistory() }
        button("Branches") { chooseBranch() }
        button("Clear pending changes") {
            AlertDialog.Builder(this).setTitle("Clear staged changes?")
                .setMessage("This removes all unpushed local change entries.")
                .setNegativeButton("Cancel", null).setPositiveButton("Clear") { _, _ -> queue.clear(); showGit() }.show()
        }
        label("Note: GitHub REST commits are used for remote file changes. This is not the MGit local Git engine; no local .git repository is created or modified.")
    }

    private fun showConfig() {
        val repo = selectedRepo ?: return
        val text = "Remote name: origin\nRemote URL: ${repo.optString("clone_url")}\nOwner: ${repo.optString("owner")?.let { (it as? JSONObject)?.optString("login") } ?: ""}\nBranch: $currentBranch\nCredential: stored in Android Keystore"
        AlertDialog.Builder(this).setTitle("Config").setMessage(text)
            .setPositiveButton("OK", null).show()
    }

    private fun pull(force: Boolean) {
        val repo = selectedRepo ?: return
        val action = if (force) "Force Pull" else "Pull"
        AlertDialog.Builder(this).setTitle(action)
            .setMessage(if (force) "Force Pull refreshes the remote view and discards all pending local changes. Continue?" else "Refresh the selected branch and discard nothing. Continue?")
            .setNegativeButton("Cancel", null).setPositiveButton("Continue") { _, _ ->
                if (force) queue.clear()
                loadContents(currentPath)
                status.text = "$action: remote content refreshed"
            }.show()
    }

    private fun confirmForcePull() { pull(true) }

    private fun confirmDeleteRemote() {
        val repo = selectedRepo ?: return
        val fullName = repo.optString("full_name")
        val owner = repo.optJSONObject("owner")?.optString("login").orEmpty()
        val nameInput = EditText(this).apply {
            hint = fullName
            setSingleLine(true)
            setTextColor(0xFF202832.toInt())
        }
        val nameBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 12, 28, 8)
            addView(TextView(this@MainActivity).apply {
                text = "To continue, type the exact repository name:"
                textSize = 14f
                setTextColor(0xFF263238.toInt())
            })
            addView(nameInput, LinearLayout.LayoutParams(-1, 52))
            addView(TextView(this@MainActivity).apply {
                text = fullName
                textSize = 12f
                setTextColor(0xFF667788.toInt())
                setPadding(0, 6, 0, 0)
            })
        }
        AlertDialog.Builder(this)
            .setTitle("Delete $fullName")
            .setMessage("This action permanently deletes the GitHub repository and cannot be undone.")
            .setView(nameBox)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue to GitHub verification", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        if (nameInput.text.toString().trim() != fullName) {
                            nameInput.error = "Repository name does not match"
                            return@setOnClickListener
                        }
                        dialog.dismiss()
                        showGitHubDeleteVerification(owner, repo.optString("name"), fullName)
                    }
                }
                dialog.show()
            }
    }

    private fun showGitHubDeleteVerification(owner: String, repository: String, fullName: String) {
        AlertDialog.Builder(this)
            .setTitle("GitHub security verification")
            .setMessage(
                "The next screen is GitHub's real repository deletion page. " +
                "If GitHub requests an email verification code, enter it only on GitHub. " +
                "Then type the exact repository name and complete GitHub's final confirmation. " +
                "InToGitHub cannot read or validate GitHub's email code."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Open GitHub") { _, _ ->
                val url = "https://github.com/$owner/$repository/settings"
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    AlertDialog.Builder(this)
                        .setTitle("After GitHub confirms deletion")
                        .setMessage("Complete all confirmation steps on GitHub. When finished, return here and refresh the repository list.")
                        .setPositiveButton("Refresh repositories") { _, _ ->
                            selectedRepo = null
                            fetchRepos()
                        }
                        .setNegativeButton("Later", null)
                        .show()
                } catch (e: Exception) {
                    toast("Could not open GitHub: ${e.message}")
                }
            }
            .show()
    }

    private fun chooseBranch() {
        val repo = selectedRepo ?: return
        runTask("Loading branches…") {
            branches = apiArray("GET", "/repos/${repo.optString("full_name")}/branches?per_page=100")
            val allNames = (0 until branches.length()).map { branches.getJSONObject(it).optString("name") }
            done("${allNames.size} branches loaded") {
                val search = EditText(this).apply { hint = "Search branches" }
                val list = ListView(this)
                val adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1, allNames.toMutableList())
                list.adapter = adapter
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(18, 4, 18, 4); addView(search); addView(list, LinearLayout.LayoutParams(-1, 420)) }
                val dialog = AlertDialog.Builder(this).setTitle("Select branch").setView(box).setNegativeButton("Close", null).create()
                search.addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        adapter.clear()
                        adapter.addAll(allNames.filter { it.contains(s.toString(), true) })
                    }
                    override fun afterTextChanged(s: android.text.Editable?) {}
                })
                list.setOnItemClickListener { _, _, position, _ ->
                    currentBranch = adapter.getItem(position) ?: currentBranch
                    currentPath = ""; dialog.dismiss(); showProject()
                }
                dialog.show()
            }
        }
    }

    private fun showHistory() {
        val repo = selectedRepo ?: return
        runTask("Loading commit history…") {
            val commits = apiArray("GET", "/repos/${repo.optString("full_name")}/commits?sha=${enc(currentBranch)}&per_page=50")
            val rows = (0 until commits.length()).map { i ->
                val c = commits.getJSONObject(i)
                val commit = c.optJSONObject("commit") ?: JSONObject()
                val author = commit.optJSONObject("author") ?: JSONObject()
                Triple(c.optString("sha"), "${commit.optString("message").lineSequence().firstOrNull()} · ${author.optString("name")}", "${c.optString("sha").take(7)}  ${commit.optString("message").lineSequence().firstOrNull()}\\n${author.optString("name")} · ${author.optString("date")}")
            }
            done("${commits.length()} commits loaded") {
                val search = EditText(this).apply { hint = "Search commit message or author" }
                val list = ListView(this)
                val adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1, rows.map { it.third }.toMutableList())
                list.adapter = adapter
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(18, 4, 18, 4); addView(search); addView(list, LinearLayout.LayoutParams(-1, 460)) }
                val filtered = rows.toMutableList()
                search.addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        filtered.clear()
                        filtered.addAll(rows.filter { it.second.contains(s.toString(), true) || it.first.startsWith(s.toString(), true) })
                        adapter.clear(); adapter.addAll(filtered.map { it.third })
                    }
                    override fun afterTextChanged(s: android.text.Editable?) {}
                })
                val dialog = AlertDialog.Builder(this).setTitle("Commit history").setView(box).setNegativeButton("Close", null).create()
                list.setOnItemClickListener { _, _, position, _ -> showCommitDetail(filtered[position].first); dialog.dismiss() }
                dialog.show()
            }
        }
    }

    private fun showCommitDetail(sha: String) {
        val repo = selectedRepo ?: return
        runTask("Loading commit…") {
            val c = api("GET", "/repos/${repo.optString("full_name")}/commits/$sha")
            val files = c.optJSONArray("files") ?: JSONArray()
            val text = buildString {
                append("Commit: ${sha.take(7)}\n\n")
                append(c.optJSONObject("commit")?.optJSONObject("message") ?: "")
                append("\n\nChanged files:\n")
                for (i in 0 until files.length()) append("• ${files.getJSONObject(i).optString("status")} ${files.getJSONObject(i).optString("filename")}\n")
            }
            done("Commit details loaded") { AlertDialog.Builder(this).setTitle("Commit detail").setMessage(text).setPositiveButton("OK", null).show() }
        }
    }

    // ---------------- GitHub API helpers ----------------

    private fun requireAuth(): Boolean {
        if (token.isBlank()) { showAccount(); toast("Connect GitHub first"); return false }
        return true
    }

    private fun api(method: String, path: String, payload: JSONObject? = null): JSONObject {
        val result = request("https://api.github.com$path", method, payload?.toString())
        return if (result.isBlank()) JSONObject() else JSONObject(result)
    }

    private fun apiArray(method: String, path: String): JSONArray {
        val result = request("https://api.github.com$path", method, null)
        return JSONArray(result)
    }

    private fun apiAny(method: String, path: String): Any {
        val result = request("https://api.github.com$path", method, null)
        return if (result.trim().startsWith("[")) JSONArray(result) else JSONObject(result)
    }

    private fun request(url: String, method: String, payload: String?): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20000
        conn.readTimeout = 30000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        conn.setRequestProperty("User-Agent", "InToGitHub-Android")
        conn.setRequestProperty("Authorization", "Bearer $token")
        if (payload != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        if (code !in 200..299) {
            val message = try { JSONObject(text).optString("message") } catch (_: Exception) { text }
            error("GitHub API $code: $message")
        }
        return text
    }

    private fun postForm(url: String, values: Map<String, String>): Map<String, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"; conn.doOutput = true
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        val form = values.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        conn.outputStream.use { it.write(form.toByteArray()) }
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        val obj = JSONObject(text)
        return obj.keys().asSequence().associateWith { obj.optString(it) }
    }

    private fun getContent(path: String): ByteArray {
        val repo = selectedRepo ?: error("No repository selected")
        val obj = api("GET", "/repos/${repo.optString("full_name")}/contents/${encodePath(path)}?ref=${enc(currentBranch)}")
        val encoded = obj.optString("content").replace("\n", "")
        if (encoded.isNotBlank()) return Base64.decode(encoded, Base64.DEFAULT)
        val download = obj.optString("download_url")
        if (download.isBlank()) error("File content is not available through the API")
        val conn = URL(download).openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer $token")
        return conn.inputStream.use { it.readBytes() }
    }

    private fun getSha(path: String): String = getShaOrNull(path) ?: error("File not found: $path")
    private fun getShaOrNull(path: String): String? = try {
        api("GET", "/repos/${selectedRepo!!.optString("full_name")}/contents/${encodePath(path)}?ref=${enc(currentBranch)}").optString("sha").takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun encodePath(s: String) = s.split("/").filter { it.isNotEmpty() }.joinToString("/") { enc(it) }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
    }

    companion object {
        private val queue = mutableListOf<PendingChange>()
    }
}

/** AES/GCM credential storage backed by a non-exportable Android Keystore key. */
private object SecureStore {
    private const val PREF = "intogithub_secure"
    private const val KEY = "github_token"
    private const val ALIAS = "InToGitHubTokenKey"

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    fun write(activity: Activity, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        activity.getSharedPreferences(PREF, Activity.MODE_PRIVATE).edit()
            .putString(KEY, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    fun read(activity: Activity): String {
        return try {
            val packed = activity.getSharedPreferences(PREF, Activity.MODE_PRIVATE).getString(KEY, null) ?: return ""
            val bytes = Base64.decode(packed, Base64.DEFAULT)
            val iv = bytes.copyOfRange(0, 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
        } catch (_: Exception) { "" }
    }

    fun clear(activity: Activity) {
        activity.getSharedPreferences(PREF, Activity.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
