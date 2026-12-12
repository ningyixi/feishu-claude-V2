# 导出数据库到 D:\feishu-claude-sync（供另一台电脑导入）；默认只导 SQL，不带知识库磁盘数据
# 用法：powershell -NoProfile -ExecutionPolicy Bypass -File scripts/export-for-pc2.ps1        # 仅数据库
#       ... -WithKb                                                                           # 额外带上 supplier-kb（50MB）
param([switch]$WithKb)
$ErrorActionPreference = 'Stop'
$out = 'D:\feishu-claude-sync'
New-Item -ItemType Directory -Force -Path $out | Out-Null

# 1) MySQL 全量 dump（--single-transaction 不锁库，服务在线也能导）
$pw = (Get-Content 'D:\mysql-local\.migrate_pw' -Raw).Trim()
$env:MYSQL_PWD = $pw
$mysqldump = 'D:\mysql-local\mysql-8.0.28-winx64\bin\mysqldump.exe'   # 本机是便携实例；PC2 若用系统 MySQL 改这里
if (-not (Test-Path $mysqldump)) { $mysqldump = 'mysqldump' }
$stamp = Get-Date -Format 'yyyyMMdd-HHmm'
$dump = Join-Path $out "feishu_claude_$stamp.sql"
# 3306 = 本机 mysql-local 实例
& $mysqldump --user=feishu --host=127.0.0.1 --port=3306 --single-transaction --no-tablespaces --routines --triggers --default-character-set=utf8mb4 `
    --databases feishu_claude --result-file="$dump"
if ($LASTEXITCODE -ne 0) { throw "mysqldump 失败 exit=$LASTEXITCODE" }

# 2) 知识库磁盘目录（可选，-WithKb 才带；不带时目标机 wiki 磁盘目录为空，DB 元数据仍在）
if ($WithKb) {
    robocopy 'D:\feishu-claude-data\supplier-kb' (Join-Path $out 'supplier-kb') /MIR /R:2 /W:2 /NFL /NDL /NJH | Out-Null
    if ($LASTEXITCODE -ge 8) { throw "robocopy supplier-kb 失败 exit=$LASTEXITCODE" }
    $LASTEXITCODE = 0
}

# 3) 清单与提示（含本机各数据的用途，目标机导入脚本会读它）
@"
feishu-claude 数据快照 $stamp
- SQL: $(Split-Path $dump -Leaf)（库 feishu_claude：实例/Router/知识库元数据/问答账/临时需求任务）
- supplier-kb/: $(if($WithKb){'本次已带（知识库源文件+wiki归档）'}else{'本次未带（-WithKb 可带上；不带时 wiki 磁盘目录在目标机为空，DB 元数据仍在）'})
- 不含: run/ app.jar git(走 origin) H2 config.mv.db(迁移前遗留,无用) Claude会话(目标机重新登录即可)
- 敏感: SQL 内含飞书 appSecret 明文——只在受信渠道传输,不要进网盘/git
"@ | Set-Content (Join-Path $out 'MANIFEST.txt') -Encoding UTF8

Write-Host "导出完成:" (Get-ChildItem $out | Select-Object Name, @{n='MB';e={[math]::Round($_.Length/1MB,1)}} | Out-String)
