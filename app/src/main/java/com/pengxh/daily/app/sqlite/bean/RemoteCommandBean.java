package com.pengxh.daily.app.sqlite.bean;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "remote_command_log")
public class RemoteCommandBean {
    @PrimaryKey
    @NonNull
    private String cmdId = "";//指令唯一 ID，去重主键

    @NonNull
    private String cmd = "";//命令枚举

    private String argsJson;//命令参数 JSON，可为空

    @NonNull
    private String state = "";//ACKED / RUNNING / SUCCESS / FAILED / UNSUPPORTED / DENIED

    private long receivedAt;//收到指令的时间戳

    private Long finishedAt;//到达终态的时间戳，未终态时为 null

    @NonNull
    public String getCmdId() {
        return cmdId;
    }

    public void setCmdId(@NonNull String cmdId) {
        this.cmdId = cmdId;
    }

    @NonNull
    public String getCmd() {
        return cmd;
    }

    public void setCmd(@NonNull String cmd) {
        this.cmd = cmd;
    }

    public String getArgsJson() {
        return argsJson;
    }

    public void setArgsJson(String argsJson) {
        this.argsJson = argsJson;
    }

    @NonNull
    public String getState() {
        return state;
    }

    public void setState(@NonNull String state) {
        this.state = state;
    }

    public long getReceivedAt() {
        return receivedAt;
    }

    public void setReceivedAt(long receivedAt) {
        this.receivedAt = receivedAt;
    }

    public Long getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Long finishedAt) {
        this.finishedAt = finishedAt;
    }
}
