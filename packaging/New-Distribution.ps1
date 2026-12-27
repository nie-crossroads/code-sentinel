#requires -Version 7.0
[CmdletBinding()]
param()
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$jar = Join-Path $root 'sentinel-cli/target/codesentinel.jar'
$version = ([xml](Get-Content -LiteralPath (Join-Path $root 'pom.xml') -Raw)).project.version
if ($version -notmatch '^[A-Za-z0-9_.-]+$') { throw '版本格式无效' }
if ((& java -jar $jar --version) -cne "CodeSentinel $version" -or $LASTEXITCODE) { throw '请先执行干净构建' }
$target = New-Item -ItemType Directory -Force -Path (Join-Path $PSScriptRoot 'target')
$name = "codesentinel-$version-windows-x64"
$zip = Join-Path $target.FullName "$name.zip"
$stage = [IO.Directory]::CreateTempSubdirectory('sentinel-pack-').FullName
$dir = New-Item -ItemType Directory -Path (Join-Path $stage $name)
$schema = Join-Path $root 'sentinel-report/src/main/resources/schema/review-v1.json'
$archive = [IO.Compression.ZipFile]::OpenRead($jar)
try {
    foreach ($item in 'schema/review-v1.json','templates/review.html','io/github/codesentinel/report/ReportStore.class') {
        if (!$archive.GetEntry($item)) { throw "构建缺少 $item" }
    }
    $expected = 'direct','full','plan','review','tools','verify' | ForEach-Object { "prompts/pro/$_.md" }
    $templates = @($archive.Entries | Where-Object { $_.Name -and $_.FullName.StartsWith('prompts/') })
    if ($templates.Count -ne $expected.Count -or ($templates | Where-Object Length -eq 0) -or
            (Compare-Object -ReferenceObject $expected -DifferenceObject $templates.FullName -CaseSensitive)) {
        throw '提示模板缺失、为空或含有旧版资源，请重新执行 clean verify'
    }
    if ($archive.Entries.FullName -match 'codesentinel\.local\.yml|FixtureReview\.class|OrderExample\.class|Q01\.class') {
        throw '构建包含本机配置或测试入口'
    }
} finally { $archive.Dispose() }
foreach ($item in $jar,$schema,(Join-Path $root 'LICENSE'),(Join-Path $PSScriptRoot 'README.md'),(Join-Path $PSScriptRoot 'codesentinel.cmd')) {
    Copy-Item -LiteralPath $item -Destination $dir.FullName
}
$hashes = Get-ChildItem -LiteralPath $dir.FullName -File | Sort-Object Name | ForEach-Object {
    "$((Get-FileHash -LiteralPath $_.FullName).Hash)  $($_.Name)"
}
Set-Content -LiteralPath (Join-Path $dir.FullName 'SHA256SUMS') -Value $hashes -Encoding ascii
Compress-Archive -LiteralPath $dir.FullName -DestinationPath $zip -Force
Set-Content -LiteralPath "$zip.sha256" -Value "$((Get-FileHash -LiteralPath $zip).Hash)  $name.zip" -Encoding ascii
Write-Output $zip
