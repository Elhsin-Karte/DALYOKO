package com.example.dalyoko.data.budget

const val BUDGET_ERROR_PREFIX = "[BUDGET:"

fun formatBudgetRunError(e: BudgetExceededException): String =
    "$BUDGET_ERROR_PREFIX${e.reasonCode}] ${e.message.orEmpty()}"

fun isBudgetRelatedErrorText(text: String?): Boolean =
    text != null && (text.startsWith(BUDGET_ERROR_PREFIX) || text.contains("预算") || text.contains("budget", ignoreCase = true))
