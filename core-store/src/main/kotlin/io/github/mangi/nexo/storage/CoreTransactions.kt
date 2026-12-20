package io.github.mangi.nexo.storage

import androidx.room.RoomDatabase
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.room.withTransaction as frameworkTransaction

/** Only driver-backed databases opt in. Other stores keep Room's Android transaction context. */
interface DriverBackedStore

suspend fun <R> RoomDatabase.withTransaction(block: suspend () -> R): R =
    if (this is DriverBackedStore) useWriterConnection { writer ->
        writer.immediateTransaction { block() }
    } else frameworkTransaction(block)
