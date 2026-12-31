package com.example.data

sealed interface ToolExecutionResult {
    data class Success(
        val data: Map<String, Any?>,
        val activityDetail: String,
    ) : ToolExecutionResult

    data class Failure(
        val errorCode: String,
        val errorMessage: String,
        val outcome: String = "ERROR",
        val activityDetail: String = errorMessage,
    ) : ToolExecutionResult
}
