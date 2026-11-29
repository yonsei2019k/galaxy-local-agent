package com.user.localagent.connections

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.user.localagent.MainActivity

/** Existing internal intents lead to the shared page. OAuth callbacks retain their own activities. */
class ConnectionsActivity:Activity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this,MainActivity::class.java)
            .putExtra("open_connections",true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
