# 在另一台电脑（PC2）导入 PC1 导出的数据。前置：PC2 已装 MySQL8 并建好
# 用户 feishu（或改下面的 -u），端口默认 3306（不同则同步改 run-backend-detached.ps1 的 FEISHU_MYSQL_URL）
# 用法：把 D:\feishu-claude-sync 整个拷/同步到 PC2 同路径后运行本脚本
$ErrorActionPreference = 'Stop'
$src = 'D:\feishu-claude-sync'

# 1) 找最新一份 dump
$dump = Get-ChildItem $src -Filter 'feishu_claude_*.sql' | Sort-Object Name -Descending | Select-Object -First 1
if (-not $dump) { throw "没找到 dump 文件: $src\feishu_claude_*.sql" }
Write-Host "导入: $($dump.Name)"

# 2) 建库（幂等）+ 灌入 —— 交互式输入 feishu 用户密码；与 PC1 不同密码就先用 ALTER USER 对齐
$sql = @"
CREATE DATABASE IF NOT EXISTS feishu_claude CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
SOURCE $($dump.FullName.Replace('\','/'));
"@
& mysql --user=feishu --host=127.0.0.1 --port=3306 -p -e $sql
if ($LASTEXITCODE -ne 0) { throw "导入失败 exit=$LASTEXITCODE" }

# 3) 知识库磁盘目录（仅当快照带了才导——默认导出只有 SQL，不带 kb）
if (Test-Path (Join-Path $src 'supplier-kb')) {
    robocopy (Join-Path $src 'supplier-kb') 'D:\feishu-claude-data\supplier-kb' /MIR /R:2 /W:2 /NFL /NDL /NJH | Out-Null
    $LASTEXITCODE = 0
} else {
    Write-Host "快照未含 supplier-kb，跳过（本次只同步数据库）"
}
New-Item -ItemType Directory -Force -Path 'D:\feishu-claude-data\run' | Out-Null

Write-Host @"
数据导入完成。继续手工步骤（一次性）:
1) git clone 本项目 + 前端 npm i && npm run build + mvn package（代码走 origin，不在本快照里）
2) 启动脚本 scripts/run-backend-detached.ps1 —— 若本机 MySQL 密码/端口不同，先改其中 FEISHU_MYSQL_URL
3) lark-cli auth login（Router 私聊轮询/需求评论都靠它;登录态不跨机迁移,重新扫码即可）
4) 检查实例工作目录: UPDATE bot_instance SET claude_working_dir='<PC2上的真实仓库路径>' WHERE id=...
   （库里存的是 PC1 的 Z:\ 或 D:\ 路径，PC2 上没有对应目录的实例会答不了代码问题）
5) 重要：两台电脑【不要同时运行】本项目后端——同一批飞书应用会双 WS 连接，事件随机投递
   互相吞；Router 私聊轮询的防重表是进程内存态，双开会双发回复。谁跑谁开，另一个保持停止。
"@
