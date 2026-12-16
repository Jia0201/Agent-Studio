# 02 Java开发规范

- Java 17 为编译目标。使用 UTF-8、四空格缩进，沿用 AOSP 格式。类名描述职责，避免把线上处理器命名为 `*Test`。
- 必需依赖通过构造器传入。临时资源用 try-with-resources，禁止静默吞掉业务异常。
- 在服务端入口执行[参数与权限校验](16-防御性编程规范.md)。凭据对象不得使用会输出敏感字段的默认 `toString()`，注意 record、自动生成方法及异常消息。禁止将整个配置对象传给日志或响应序列化器。

**示例**　显式判断缺省值，保留合法的零值。

```java
static double temperature(Double value, double fallback) {
    return value == null ? fallback : value;
}
```

**验收**　在同包的 `src/test/java` 下覆盖缺省、零值和正常值。例中传入 `0.0` 必须返回 `0.0`。

[返回规范目录](README.md)
