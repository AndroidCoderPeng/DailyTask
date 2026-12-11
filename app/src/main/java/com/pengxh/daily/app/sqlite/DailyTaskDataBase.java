package com.pengxh.daily.app.sqlite;

import androidx.annotation.NonNull;
import androidx.room.Database;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import com.pengxh.daily.app.sqlite.bean.DailyTaskBean;
import com.pengxh.daily.app.sqlite.bean.NotificationBean;
import com.pengxh.daily.app.sqlite.bean.RemoteCommandBean;
import com.pengxh.daily.app.sqlite.dao.DailyTaskBeanDao;
import com.pengxh.daily.app.sqlite.dao.NotificationBeanDao;
import com.pengxh.daily.app.sqlite.dao.RemoteCommandBeanDao;

@Database(entities = {DailyTaskBean.class, NotificationBean.class, RemoteCommandBean.class}, version = 2, exportSchema = false)
public abstract class DailyTaskDataBase extends RoomDatabase {
    public abstract DailyTaskBeanDao dailyTaskDao();

    public abstract NotificationBeanDao noticeDao();

    public abstract RemoteCommandBeanDao remoteCommandDao();

    public static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("CREATE TABLE IF NOT EXISTS `remote_command_log` (" +
                    "`cmdId` TEXT NOT NULL, `cmd` TEXT NOT NULL, `argsJson` TEXT, " +
                    "`state` TEXT NOT NULL, `receivedAt` INTEGER NOT NULL, `finishedAt` INTEGER, " +
                    "PRIMARY KEY(`cmdId`))");
        }
    };
}
