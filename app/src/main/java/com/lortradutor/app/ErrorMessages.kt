package com.lortradutor.app

import android.content.Context

/** Explica o erro e o que fazer, em vez de mostrar o código do servidor. */
fun Throwable.userMessage(context: Context): String = when ((this as? ApiException)?.kind) {
    ApiErrorKind.MISSING_KEY -> context.getString(R.string.err_missing_key)
    ApiErrorKind.INVALID_KEY -> context.getString(R.string.err_invalid_key, message.orEmpty())
    ApiErrorKind.QUOTA -> context.getString(R.string.err_quota)
    ApiErrorKind.NETWORK -> context.getString(R.string.err_network)
    else -> context.getString(R.string.msg_error_prefix, message ?: javaClass.simpleName)
}
