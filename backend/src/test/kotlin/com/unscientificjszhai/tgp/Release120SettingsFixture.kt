package com.unscientificjszhai.tgp

/** 按发行版 tag 1.2.0 的完整设置结构构造，凭据为虚构值，不包含开发分支后续新增字段。 */
internal const val RELEASE_1_2_0_SETTINGS_JSON = """{
    "telegramToken": "",
    "chatId": "",
    "proxy": null,
    "ai": {
        "provider": "OPENAI",
        "geminiApiKey": "",
        "openAiApiKey": "test-key",
        "openAiBaseUrl": "https://gateway.example/v1",
        "selectedModel": "third-party-model",
        "agentEnabled": false,
        "agentChatId": "",
        "globalContext": "",
        "autoCleanContextIntervalMinutes": 0,
        "silentContextCleanup": false,
        "mcpServers": [],
        "httpToolSettings": {
            "enabled": false,
            "targets": [],
            "requestTimeoutMillis": 10000,
            "maxConcurrentRequests": 2
        }
    },
    "accessControl": {"enabled": false, "rules": []}
}"""
