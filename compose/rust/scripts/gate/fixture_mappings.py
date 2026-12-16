"""历史测试语料以渠道为单位指定同一目标账户，逐组明确传递已有选择。"""


def mapped_inputs(cli_json, path, account_id):
    prepared = cli_json("import", "prepare", path)
    args = ["--preparation-id", prepared["preparation_id"]]
    for group in prepared["sources"]:
        args.extend(["--map", f"{group['ref']}={account_id}"])
    return args
