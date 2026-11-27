# REMOTE X 0.3 protocol

Authenticated WebSocket peers: `agent` and `controller`. Server forwards only allowlisted JSON message types and binary data.

JSON messages: `status`, `get_status`, `touch`, `swipe`, `screen_stop`, `sms_compose`, `dialer`, `file_offer`, `file_done`, `pong`.

Binary frames: first byte `0x53` means JPEG screen frame; first byte `0x46` means file chunk. File payload is capped at 20 MiB total by the Android client; individual WebSocket binary packets are capped at 1.5 MB by server.

Touch coordinates are normalized to 0..1 and converted to Agent display coordinates by AccessibilityService. The service is explicitly enabled by the device owner and does not retrieve window contents.
