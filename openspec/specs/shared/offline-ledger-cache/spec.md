# shared/offline-ledger-cache Specification

## Purpose

[在线客户端](../client-operations/spec.md)通过服务端读取账本。此处约束端侧保留的会话、未决写入等恢复材料的加密、隔离与清理。

## Requirements
### Requirement: 缓存加密与登出清理

端侧缓存 MUST 以加密形式落盘。Android／iOS 密钥 MUST 取自平台安全存储；Web MUST 使用浏览器持久密钥自动解锁，MUST NOT 要求额外缓存密码，MUST NOT 把数据库密钥以明文保存到 localStorage 或 IndexedDB。Web 不保证抵御完整浏览器配置文件复制或同源恶意脚本。整个账号退出或工作区不再可访问时，端侧 MUST 清除对应缓存与密钥。单个登录令牌失效时，端侧 MUST 仅移除该令牌的身份和记账恢复记录。同一范围仍有其他会话记录时 MUST 保留对应密钥，最后一个会话清空时 MUST 删除该范围的数据库和密钥；密钥不可用或损坏时 MUST NOT 静默创建替代密钥或降级为明文缓存。

#### Scenario: 重新打开网页自动解锁

- **WHEN** 使用者仍处于有效登录范围且重新打开已有加密缓存的网页
- **THEN** 网页 MUST 使用该范围的浏览器持久密钥解锁缓存，不要求额外密码
- **AND** 服务地址、使用者或工作区不同的缓存 MUST NOT 共用数据库密钥

#### Scenario: 浏览器密钥不可用

- **WHEN** 已有缓存的密钥读取或解密失败
- **THEN** 网页 MUST 报告失败，MUST NOT 静默重建密钥、读取不匹配缓存或保存明文事实

#### Scenario: 登出后清理

- **WHEN** 使用者登出账号
- **THEN** 端侧 MUST 删除本地缓存与缓存密钥
- **AND** 在重新登录前 MUST 无法读取任何账本记录

#### Scenario: 同一工作区先后两次登录

- **WHEN** 旧令牌失效时，同一使用者的新会话仍有未完成记账操作
- **THEN** 客户端 MUST 删除旧会话身份和恢复记录，并保留新操作与密钥
- **AND** 最后一个会话失效后 MUST 一并删除该范围的数据库和密钥

### Requirement: 工作区隔离

客户端 MUST 按服务地址、账号和工作区隔离本地记录与在线请求结果。切换工作区后 MUST 只展示目标工作区的数据，MUST NOT 用旧工作区的迟到响应覆盖当前内容。

#### Scenario: 切换工作区

- **WHEN** 用户从工作区 A 切换到工作区 B
- **THEN** 客户端 MUST 只展示 B 的数据，不得继续读取 A 的记账恢复记录或助手对话
- **AND** 来自 A 的请求即使稍后返回也不得改变 B 的展示
