package com.pengxh.daily.app.sqlite

import com.pengxh.daily.app.DailyTaskApplication
import com.pengxh.daily.app.sqlite.bean.DailyTaskBean
import com.pengxh.daily.app.sqlite.bean.NotificationBean
import com.pengxh.daily.app.sqlite.bean.RemoteCommandBean
import java.time.LocalDate

object DatabaseWrapper {
    private val dailyTaskDao by lazy { DailyTaskApplication.get().dataBase.dailyTaskDao() }

    suspend fun loadAllTask(): MutableList<DailyTaskBean> {
        return dailyTaskDao.loadAll()
    }

    suspend fun isTaskTimeExist(time: String): Boolean {
        return dailyTaskDao.queryTaskByTime(time) > 0
    }

    suspend fun updateTask(bean: DailyTaskBean) {
        dailyTaskDao.update(bean)
    }

    suspend fun deleteTask(bean: DailyTaskBean) {
        dailyTaskDao.delete(bean)
    }

    suspend fun insert(bean: DailyTaskBean) {
        dailyTaskDao.insert(bean)
    }

    /*****************************************************************************************/
    private val noticeDao by lazy { DailyTaskApplication.get().dataBase.noticeDao() }

    suspend fun loadCurrentDayNotice(): MutableList<NotificationBean> {
        return noticeDao.loadCurrentDayNotice("${LocalDate.now()}")
    }

    suspend fun deleteNoticesBefore(cutoff: String): Int {
        return noticeDao.deleteNoticesBefore(cutoff)
    }

    suspend fun insertNotice(bean: NotificationBean) {
        noticeDao.insert(bean)
    }

    /*****************************************************************************************/
    private val remoteCommandDao by lazy { DailyTaskApplication.get().dataBase.remoteCommandDao() }

    suspend fun queryRemoteCommand(cmdId: String): RemoteCommandBean? {
        return remoteCommandDao.queryByCmdId(cmdId)
    }

    // cmdId 已存在时静默忽略（IGNORE），是否重发终态由调用方按查询结果决定
    suspend fun insertRemoteCommand(bean: RemoteCommandBean) {
        remoteCommandDao.insert(bean)
    }

    suspend fun updateRemoteCommandState(cmdId: String, state: String, finishedAt: Long?) {
        remoteCommandDao.updateState(cmdId, state, finishedAt)
    }
}
