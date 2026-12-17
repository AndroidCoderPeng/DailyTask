package com.pengxh.daily.app.model;

import com.google.gson.annotations.SerializedName;
import com.pengxh.daily.app.sqlite.bean.DailyTaskBean;

import java.util.List;

import kotlin.Triple;

/**
 * 导出数据模型
 */
public class ExportDataModel {
    @SerializedName("overtime")
    private int waitTime; // 等待时间（秒）
    private int timeRange; // 时间范围
    private Integer msgChannel; // 消息渠道，null 表示未配置
    private String targetAppPkg; // 目标应用
    private Integer resultSource; // 结果来源，null 表示未配置

    private String remoteCommand; // 口令
    private String msgTitle; // 打卡消息标题
    private String wxKey; // 企业微信消息Key
    private String customWorkdays; // 自定义工作日

    private boolean detectGesture = true; // 检测手势
    private boolean backToHome = true; // 返回桌面
    private boolean autoRecycle = true; // 任务每日自动循环
    private boolean randomTime = true; // 随机时间
    private boolean skipHoliday = true; // 跳过节假日
    private boolean skipRestDay = true; // 跳过休息日
    private boolean savePower = true; // 省电模式
    private boolean remoteClockInCapture = true; // 远程打卡指令返回截图

    private Triple<String, String, String> emailConfig; // 邮箱配置<发件箱、授权码、收件箱>
    private MqttBrokerConfig mqttConfig; // MQTT 服务器配置，不包含设备配对信息
    private List<DailyTaskBean> tasks; // 任务列表

    public int getWaitTime() {
        return waitTime;
    }

    public void setWaitTime(int waitTime) {
        this.waitTime = waitTime;
    }

    public int getTimeRange() {
        return timeRange;
    }

    public void setTimeRange(int timeRange) {
        this.timeRange = timeRange;
    }

    public Integer getMsgChannel() {
        return msgChannel;
    }

    public String getTargetAppPkg() {
        return targetAppPkg;
    }

    public void setTargetAppPkg(String targetAppPkg) {
        this.targetAppPkg = targetAppPkg;
    }

    public void setMsgChannel(Integer msgChannel) {
        this.msgChannel = msgChannel;
    }

    public Integer getResultSource() {
        return resultSource;
    }

    public void setResultSource(Integer resultSource) {
        this.resultSource = resultSource;
    }

    public String getRemoteCommand() {
        return remoteCommand;
    }

    public void setRemoteCommand(String remoteCommand) {
        this.remoteCommand = remoteCommand;
    }

    public String getMsgTitle() {
        return msgTitle;
    }

    public void setMsgTitle(String msgTitle) {
        this.msgTitle = msgTitle;
    }

    public String getWxKey() {
        return wxKey;
    }

    public void setWxKey(String wxKey) {
        this.wxKey = wxKey;
    }

    public String getCustomWorkdays() {
        return customWorkdays;
    }

    public void setCustomWorkdays(String customWorkdays) {
        this.customWorkdays = customWorkdays;
    }


    public boolean isDetectGesture() {
        return detectGesture;
    }

    public void setDetectGesture(boolean detectGesture) {
        this.detectGesture = detectGesture;
    }

    public boolean isBackToHome() {
        return backToHome;
    }

    public void setBackToHome(boolean backToHome) {
        this.backToHome = backToHome;
    }

    public boolean isAutoRecycle() {
        return autoRecycle;
    }

    public void setAutoRecycle(boolean autoRecycle) {
        this.autoRecycle = autoRecycle;
    }

    public boolean isRandomTime() {
        return randomTime;
    }

    public void setRandomTime(boolean randomTime) {
        this.randomTime = randomTime;
    }

    public boolean isSkipHoliday() {
        return skipHoliday;
    }

    public void setSkipHoliday(boolean skipHoliday) {
        this.skipHoliday = skipHoliday;
    }

    public boolean isSkipRestDay() {
        return skipRestDay;
    }

    public void setSkipRestDay(boolean skipRestDay) {
        this.skipRestDay = skipRestDay;
    }

    public boolean isSavePower() {
        return savePower;
    }

    public void setSavePower(boolean savePower) {
        this.savePower = savePower;
    }

    public boolean isRemoteClockInCapture() {
        return remoteClockInCapture;
    }

    public void setRemoteClockInCapture(boolean remoteClockInCapture) {
        this.remoteClockInCapture = remoteClockInCapture;
    }

    public Triple<String, String, String> getEmailConfig() {
        return emailConfig;
    }

    public void setEmailConfig(Triple<String, String, String> emailConfig) {
        this.emailConfig = emailConfig;
    }

    public MqttBrokerConfig getMqttConfig() {
        return mqttConfig;
    }

    public void setMqttConfig(MqttBrokerConfig mqttConfig) {
        this.mqttConfig = mqttConfig;
    }

    public List<DailyTaskBean> getTasks() {
        return tasks;
    }

    public void setTasks(List<DailyTaskBean> tasks) {
        this.tasks = tasks;
    }
}
