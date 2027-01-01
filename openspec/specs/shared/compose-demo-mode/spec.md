# compose-demo-mode Specification

## Purpose

为 Compose 页面开发和跨端 QA 提供可在 Android、iOS 与 Web 启动的真实应用演示环境；它以合成数据运行共享页面，不依赖 API 后端或真实账户凭据。

## Requirements

### Requirement: Compose demo mode is isolated to development and QA builds

Compose MUST provide an explicitly selected demo mode in Android, iOS, and Web development/QA builds. Demo mode MUST use an in-memory session and finance data graph, MUST NOT instantiate the production API client, read the platform token store, access user-selected files, or send requests to an API server. Requests for static resources such as fonts MAY use their configured CDN. Release builds MUST NOT expose a route or control that enters demo mode.

The `FT_COMPOSE_DEMO_MODE` build environment variable MUST populate one shared BuildKonfig value consumed by the Compose targets. When the variable is unset or false, demo mode MUST be disabled. Android and iOS Release entry points and the production Web build MUST force demo mode off, even when the variable is true.

#### Scenario: Start a demo build without an API server

- **WHEN** a developer or QA operator explicitly starts a supported target in demo mode without an API server
- **THEN** the app MUST render the shared Compose application without reading real credentials or sending a request to an API server
- **AND** any static-resource requests MUST remain separate from API-server traffic

#### Scenario: Select demo mode with the build environment

- **WHEN** `FT_COMPOSE_DEMO_MODE=true` is present while building an Android, iOS, or Web development/QA target
- **THEN** that target MUST receive the shared demo-mode value through BuildKonfig
- **AND** Android and iOS Release entry points and the production Web build MUST keep demo mode disabled

#### Scenario: Start a release build

- **WHEN** a user starts a production Android, iOS, or Web build
- **THEN** the app MUST use its normal production entry point
- **AND** no demo-mode launcher, flag, URL, or in-app control MUST make mock data accessible

### Requirement: Demo mode reuses every Compose page and primary flow

Demo mode MUST render the same shared Compose screens used by the production graph, including authentication and workspace access, invitation, cash ledger, cash categories, cash import, investment holdings, investment events, and workspace management. It MUST provide a fixed synthetic signed-in user and writable demo workspace so the main flows can be explored without a scenario picker.

#### Scenario: Explore the main destinations

- **WHEN** a developer or QA operator opens each Compose destination in demo mode
- **THEN** the app MUST render the production Compose screen for that destination with deterministic synthetic data
- **AND** navigation and actions MUST retain the same labels, semantics, and response layout as the production screen

#### Scenario: Exercise authentication and workspace access

- **WHEN** the demo user signs out, submits the authentication form, selects or creates a workspace, or opens a synthetic invitation
- **THEN** the session repository MUST complete the UI flow locally with the fixed demo identity
- **AND** it MUST NOT store credentials or contact an authentication service

### Requirement: Demo mutations remain in memory and reset on restart

Demo repositories MUST reflect supported create, update, classify, delete, workspace, and import actions in the active app session. They MUST initialize from deterministic synthetic seed data, apply the existing ledger filters with exact decimal comparisons, and discard all mutations when the process restarts; demo data MUST NOT be written to production storage.

#### Scenario: 演示修改仅在当前进程可见

- **WHEN** 用户在演示中成功新增一笔收支并重新打开账本
- **THEN** 当前进程 MUST 显示新增记录，真实账本保持不变

#### Scenario: 重启后恢复演示数据

- **WHEN** 用户修改了演示数据后结束应用进程，再次启动演示
- **THEN** 应用 MUST 从原始合成数据开始，不保留上个进程的新增、编辑、分类、导入或删除结果

#### Scenario: Filter seeded ledger records by exact signed amounts

- **WHEN** the developer applies a valid minimum and maximum amount to the demo ledger
- **THEN** the demo repository MUST return only records within the signed range using exact decimal comparison

#### Scenario: 演示账本输入非法金额

- **WHEN** 用户在金额筛选中输入无法解析的内容
- **THEN** 演示 MUST 使用正式账本相同的校验反馈，保留已应用结果，允许修正后再应用

#### Scenario: 加载成功但没有匹配项

- **WHEN** 测试注入成功的空查询结果
- **THEN** 页面 MUST 显示正式空状态，不显示加载失败或虚构记录

#### Scenario: 请求延迟后失败

- **WHEN** 测试延迟查询再返回读取错误
- **THEN** 页面 MUST 先显示加载状态并限制依赖结果的操作，再展示失败与重试入口
- **AND** 测试注入 MUST NOT 在应用内增加场景选择器

### Requirement: Demo import uses a built-in synthetic statement

The demo import flow MUST provide a built-in synthetic statement and complete file recognition, scanning, mapping, preview, and commit through the in-memory repositories. It MUST NOT open the system file picker, read a user file, or contact an import service.

#### Scenario: Complete a synthetic statement import

- **WHEN** a developer or QA operator starts import in demo mode and selects the built-in synthetic statement
- **THEN** the shared import screen MUST progress through recognition, scan, account mapping, preview, relation review, and commit
- **AND** the committed synthetic records MUST appear in the current in-memory demo session

#### Scenario: Cancel or retry synthetic import

- **WHEN** the operator cancels or retries the demo import flow
- **THEN** the import screen MUST keep its production cancellation, retry, loading, error, and success semantics
- **AND** it MUST not read or upload an external file

### Requirement: 演示同笔支付预览与保存一致

演示模式 MUST 沿用收支账本的同笔支付展示和确认规则。关联预览与确认后详情 MUST 展示同一发生时间、金额和币种，来源流水各自保留原值。尚未确认的预览 MUST NOT 改动账本。

#### Scenario: 从银行卡流水手动关联对应的微信支付

- **WHEN** 演示账本中微信与银行卡的两笔同额流水已有一条同笔支付建议，用户从银行卡一侧手动选择微信流水并确认
- **THEN** 预览、保存及重新打开的详情 MUST 使用相同的微信发生时间，账本只显示一笔支出
- **AND** 两端都 MUST 不再显示这条已解决的建议，其他独立建议保持不变

#### Scenario: 接受建议或返回

- **WHEN** 直接接受同一对流水的建议并确认
- **THEN** 演示的时间、金额、币种和待确认状态 MUST 与手动关联的结果一致，重复提交同一个确认只生效一次
- **AND** 仅查看预览后返回 MUST 仍保留两笔未合并的收支与原建议
