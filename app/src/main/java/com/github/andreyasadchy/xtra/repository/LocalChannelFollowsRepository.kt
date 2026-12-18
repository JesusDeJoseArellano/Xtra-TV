package com.github.andreyasadchy.xtra.repository

import com.github.andreyasadchy.xtra.db.LocalChannelFollowsDao
import com.github.andreyasadchy.xtra.model.ui.LocalChannelFollow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class LocalChannelFollowsRepository(
    private val localChannelFollowsDao: LocalChannelFollowsDao,
) {

    suspend fun getAll() = withContext(Dispatchers.IO) {
        localChannelFollowsDao.getAll()
    }

    suspend fun getById(id: String) = withContext(Dispatchers.IO) {
        localChannelFollowsDao.getById(id)
    }

    suspend fun save(item: LocalChannelFollow) = withContext(Dispatchers.IO) {
        localChannelFollowsDao.insert(item)
    }

    suspend fun delete(item: LocalChannelFollow) = withContext(Dispatchers.IO) {
        localChannelFollowsDao.delete(item)
    }

    suspend fun update(item: LocalChannelFollow) = withContext(Dispatchers.IO) {
        localChannelFollowsDao.update(item)
    }

    suspend fun deleteOldImages() = withContext(Dispatchers.IO) {
        localChannelFollowsDao.getAll().forEach { item ->
            item.channelLogo?.let {
                if (it.isNotBlank() && !item.userId.isNullOrBlank()) {
                    File(it).delete()
                }
            }
        }
    }
}
