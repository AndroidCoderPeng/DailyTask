package com.pengxh.daily.app.sqlite

import com.pengxh.daily.app.DailyTaskApplication
import com.pengxh.daily.app.sqlite.bean.DailyTaskBean
import com.pengxh.daily.app.sqlite.bean.NotificationBean
import com.pengxh.daily.app.sqlite.bean.RemoteCommandBean
import java.time.LocalDate

object DatabaseWrapper {
    private val dailyTaskDao by lazy { DailyTaskApplication.get().dataBase.dailyTaskDao() }

    fun loadAllTask(): MutableList<DailyTaskBean> {
        return dailyTaskDao.loadAll()
    }

    fun isTaskTimeExist(time: String): Boolean {
        return dailyTaskDao.queryTaskByTime(time) > 0
    }

    fun updateTask(bean: DailyTaskBean) {
        dailyTaskDao.update(bean)
    }

    fun deleteTask(bean: DailyTaskBean) {
        dailyTaskDao.delete(bean)
    }

    fun insert(bean: DailyTaskBean) {
        dailyTaskDao.insert(bean)
    }

    /*****************************************************************************************/
    private val noticeDao by lazy { DailyTaskApplication.get().dataBase.noticeDao() }

    fun loadCurrentDayNotice(): MutableList<NotificationBean> {
        return noticeDao.loadCurrentDayNotice("${LocalDate.now()}")
    }

    fun deleteNoticesBefore(cutoff: String): Int {
        return noticeDao.deleteNoticesBefore(cutoff)
    }

    fun insertNotice(bean: NotificationBean) {
        noticeDao.insert(bean)
    }

    /*****************************************************************************************/
    private val remoteCommandDao by lazy { DailyTaskApplication.get().dataBase.remoteCommandDao() }

    fun queryRemoteCommand(cmdId: String): RemoteCommandBean? {
        return remoteCommandDao.queryByCmdId(cmdId)
    }

    // cmdId 已存在时静默忽略（IGNORE），是否重发终态由调用方按查询结果决定
    fun insertRemoteCommand(bean: RemoteCommandBean) {
        remoteCommandDao.insert(bean)
    }

    fun updateRemoteCommandState(cmdId: String, state: String, finishedAt: Long?) {
        remoteCommandDao.updateState(cmdId, state, finishedAt)
    }
}
