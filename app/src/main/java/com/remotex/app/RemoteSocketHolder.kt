package com.remotex.app

import okhttp3.WebSocket

object RemoteSocketHolder { @Volatile var socket: WebSocket? = null }
