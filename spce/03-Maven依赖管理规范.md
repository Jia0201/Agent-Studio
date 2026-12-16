# 03 Maven依赖管理规范

- 统一使用根目录 `./mvnw`。[父 POM](../pom.xml) 管理公共版本与插件，子模块声明使用的依赖和打包入口。测试依赖限定 `test`。
- 禁止浮动版本和本机绝对路径。模块确需覆盖公共版本时，记录原因及兼容测试结果。

**示例**　独立验证平台及它依赖的模块。

```sh
./mvnw -pl studio-platform-java -am clean verify
```

**验收**　检查各模块独立产物和实际测试数。共享预览正在使用制品时，使用[隔离构建](../studio-deploy/BACKENDS.md#隔离验证)。

[返回规范目录](README.md)
