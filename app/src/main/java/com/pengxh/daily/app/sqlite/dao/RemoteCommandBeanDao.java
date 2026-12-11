package com.pengxh.daily.app.sqlite.dao;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import com.pengxh.daily.app.sqlite.bean.RemoteCommandBean;

@Dao
public interface RemoteCommandBeanDao {
    @Query("SELECT * FROM remote_command_log WHERE cmdId = :cmdId")
    RemoteCommandBean queryByCmdId(String cmdId);

    // cmdId 重复时静默忽略，由调用方查询已有记录决定重发终态还是忽略（方案 5.7）
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    void insert(RemoteCommandBean bean);

    @Query("UPDATE remote_command_log SET state = :state, finishedAt = :finishedAt WHERE cmdId = :cmdId")
    void updateState(String cmdId, String state, Long finishedAt);
}
