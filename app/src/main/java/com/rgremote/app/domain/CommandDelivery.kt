package com.rgremote.app.domain

import java.io.IOException

internal class CommandDeliveryUncertainException(cause: IOException) :
    IOException("The TV may have received the command. Check the TV before trying again.", cause)

internal class TvAccessRejectedException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

internal class UnsupportedTvCommandException(message: String) : IOException(message)

internal class IncompatibleTvResponseException(cause: Exception) :
    IOException("The TV sent an incompatible response. Try reconnecting.", cause)
