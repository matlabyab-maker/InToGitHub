package com.intogithub

import android.app.Activity
import android.os.Bundle
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 22, 18, 22)
        }
        val title = TextView(this).apply {
            text = "InToGitHub"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        page.addView(title, LinearLayout.LayoutParams(-1, -2))

        status = TextView(this).apply {
            text = "Not connected · Initial project shell"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(4, 16, 4, 16)
        }
        page.addView(status)

        addSection(page, "ACCOUNT", listOf("Sign In", "Sign Up"))
        addSection(page, "REPOSITORIES", listOf("Repositories", "Search Repository", "Create Repository", "Bulk Delete"))
        addSection(page, "PROJECT & FILES", listOf("Import Project", "Open Project", "Add File", "Add Folder", "Replace", "Delete", "Rename", "Move", "Save Project", "Save Folder", "Save File"))
        addSection(page, "GIT OPERATIONS", listOf("Config", "Pull", "All to stage", "Push", "Create Remote", "Delete Remote", "History", "Branches"))

        val note = TextView(this).apply {
            text = "Starter interface only. GitHub authentication, repository operations, MGit-compatible dialogs, file browsing and transfers are not connected yet."
            textSize = 13f
            setPadding(8, 18, 8, 12)
        }
        page.addView(note)

        val scroll = ScrollView(this).apply { addView(page) }
        setContentView(scroll)
    }

    private fun addSection(parent: LinearLayout, heading: String, actions: List<String>) {
        val label = TextView(this).apply {
            text = heading
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 18, 0, 8)
        }
        parent.addView(label)
        actions.forEach { action ->
            val button = Button(this).apply {
                text = action
                isAllCaps = false
                setOnClickListener {
                    status.text = "$action — not implemented in this starter build"
                    Toast.makeText(this@MainActivity, "$action is a placeholder", Toast.LENGTH_SHORT).show()
                }
            }
            parent.addView(button, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 4 })
        }
    }
}
