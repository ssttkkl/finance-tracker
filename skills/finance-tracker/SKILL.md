---
name: finance-tracker
description: 使用 Finance Tracker 的 ft CLI 操作个人账本、运维后端业务和测试已接入的后端流程。适用于查看账户余额、汇总收支、记账和转账、管理工作区与分类，以及准备、核对、确认或恢复现金账单导入。
---

# 使用 ft 操作账本

## 连接服务与选择工作区

先运行 `ft --version`。如未安装，在 Node.js 26.2.0 或更高版本的环境中，从项目 **Ledger CLI** 工作流的成功运行下载 artifact，解压后安装其中的 npm 包。以下命令假设当前目录中是 0.1.0 版本。[CLI 构建产物](https://github.com/ssttkkl/finance-tracker/actions/workflows/ledger-cli.yml)

```sh
npm install --global ./finance-tracker-cli-0.1.0.tgz
ft --help
```

将 `FT_CLI_SERVER` 设为用户的服务地址，也可以逐次传 `--server URL`。远端使用 HTTPS，本机环回地址可用 HTTP。先执行 `ft auth status --json`；需要登录时，通过标准输入提供密码，例如从用户指定的凭据文件读取。已有会话可直接选择工作区。

```sh
ft auth login --email "$EMAIL" --password-stdin --json < "$PASSWORD_FILE"
ft workspace list --json
ft workspace use "$WORKSPACE_ID" --json
ft account list --workspace "$WORKSPACE_ID" --json
```

从返回值选择工作区和账户的 ID。后续命令带上 `--workspace "$WORKSPACE_ID"`，防止同一会话在另一进程切换工作区后写错账本。macOS 默认使用登录钥匙串；无交互环境可由密钥管理器为各次调用注入同一 `FT_CLI_STORAGE_KEY`（32 字节密钥的 Base64）。跨进程恢复需沿用原服务、身份和状态目录（默认 `~/.finance-tracker-cli`）。

## 后端运维与业务测试

先用 `ft --help` 和对应命令组的帮助确定覆盖范围。排查在线业务时，在目标服务上用 `ft auth status --json` 核对会话，再用带工作区 ID 的命令复现。例如排查余额差异，用 `ft account show "$ACCOUNT_ID" --workspace "$WORKSPACE_ID" --json` 核对分币种余额，再用 `ft cash list --account "$ACCOUNT_ID" --workspace "$WORKSPACE_ID" --json` 查相关收支。若结果标记为 `offline: true`，只能说明本机缓存的内容；在线验证需在服务可达时重跑。

在源码仓库测试后端业务时，优先从实际安装的 CLI 发起操作并核对结果。以下命令从仓库根目录执行，使用 JDK 21 和 CLI 所需的 Node.js：

```sh
(cd compose && ./gradlew :backend:installDist :cli:stageNpm)
node --test compose/cli/test/server.test.cjs
```

该测试用合成数据、临时状态目录和独立 SQLite 库启动后端，打包安装 `ft` 后验证真实请求与收据恢复。要验证 PostgreSQL，先准备专用、库名以 `_test` 结尾的数据库，显式配置 `FT_TEST_POSTGRES_URL` 后运行同一命令。服务启动、部署、数据库迁移及 CLI 尚未覆盖的能力使用对应的运维入口；定位 HTTP 协议、存储或内部逻辑问题时运行相应专项测试。

## 查账与记账

脚本使用 `--json`，同时检查退出码。下例查询上海时区的 11 月收支、列出最近的记录，并按列表返回的 `page.items[].projection_id` 查看一笔收支和账单来源。

```sh
ft cash summary --workspace "$WORKSPACE_ID" --timezone Asia/Shanghai \
  --date-from 2026-11-01 --date-to 2026-11-30 --json
ft cash list --workspace "$WORKSPACE_ID" --limit 20 --json
ft cash show "$PROJECTION_ID" --workspace "$WORKSPACE_ID" --json
ft account show "$ACCOUNT_ID" --workspace "$WORKSPACE_ID" --json
```

续页使用原筛选条件和返回的 `page.next_cursor`，传 `--cursor "$CURSOR"`。汇总和余额按币种读取。返回 `offline: true` 时，用 `synced_at` 说明数据截至何时。明确的权限错误按错误处理。

用户要求保存一笔收入时，用已选账户 ID、原币种、十进制金额文本和带时区的发生时间。例如收到一笔 35 元报销款：

```sh
ft cash add --workspace "$WORKSPACE_ID" --account "$ACCOUNT_ID" \
  --amount 35.00 --currency CNY --type income --subtype not_applicable \
  --occurred-at '2026-11-12T12:00:00+08:00' --note '报销' --json
```

| 用户任务 | CLI 入口 |
|---|---|
| 账户间转账 | `ft cash transfer`。指定转出和转入账户、两端币种、日期、时间；跨币种时提供实际到账金额 `--to-amount` |
| 编辑、分类或删除收支 | `ft cash --help`。编辑先生成计划，按该计划及核对版本提交；批量分类和删除使用当前账本版本 |
| 查看或调整分类 | `ft category --help`。删除前用 `ft category impact ID` 查看引用影响 |
| 创建账户、管理工作区成员或邀请 | `ft account --help`、`ft workspace --help`。财务账户用账户 ID，成员操作用用户 ID |

## 导入现金账单

`ft import run "$FILE" --account-id "$ACCOUNT_ID"` 上传单个文件，由服务端解析。命令自动使用预览返回的账本版本确认导入，**会直接写入账本**。返回的 `review_ledger_seq` 是预览版本，`confirm.ledger_seq` 是提交后的版本。

已有待确认批次时，先查看预览和账户，再使用预览返回的 `ledger_seq`。下列确认命令仅用于用户同意导入的批次。

```sh
ft import mapping "$BATCH_ID"
ft import review "$BATCH_ID"
ft import confirm "$BATCH_ID" --account-id "$ACCOUNT_ID" --ledger-seq "$LEDGER_SEQ" --idempotency-key "$KEY"
```

若提示“账本已发生变化，请重新预览后再导入”，重新查看预览，确认内容后再提交。不得只查询最新版本替换原参数。

## 中断后继续

用 `ft import status "$BATCH_ID"` 查看批次。分步确认的结果未知时，在批次有效期内使用原批次、账户、版本和幂等键重试。不要重新执行 `import run` 创建新批次。批次过期或缺少原参数时，先查证入账结果。
