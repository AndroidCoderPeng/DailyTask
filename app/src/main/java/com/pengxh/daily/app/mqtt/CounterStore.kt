package com.pengxh.daily.app.mqtt

/**
 * 发送侧计数器持久化接口：next() 必须先递增并落盘、再返回新值。
 * 计数器丢失或回退等于 nonce 复用，实现必须保证原子写。
 */
interface CounterStore {
    fun next(): Long
}