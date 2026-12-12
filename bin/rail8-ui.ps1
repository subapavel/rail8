# Start the built UI server under Node's read-only permission model.
$ErrorActionPreference = 'Stop'
# Resolve linked installation directories before granting Node access to its two folders.
function Resolve-Directory([IO.DirectoryInfo] $directory) {
    if (!$directory.Parent) { return $directory.FullName }
    $parent = Resolve-Directory $directory.Parent
    $actual = Get-Item -Force -LiteralPath (Join-Path $parent $directory.Name)
    if ($actual.LinkType) {
        $target = $actual.Target[0]
        if (![IO.Path]::IsPathRooted($target)) { $target = Join-Path $parent $target }
        return Resolve-Directory (Get-Item -Force -LiteralPath $target)
    }
    return $actual.FullName
}
$root = Resolve-Directory (Get-Item -Force -LiteralPath (Split-Path -Parent $PSScriptRoot))
$server = Join-Path $root 'ui\server-build'
$screens = Join-Path $root 'ui\dist'
$flags = @('--permission', "--allow-fs-read=$server", "--allow-fs-read=$screens")
foreach ($file in $env:RAIL8_UI_TLS_CERT, $env:RAIL8_UI_TLS_KEY, $env:RAIL8_ADMIN_CA) {
    if ($file) { $flags += "--allow-fs-read=$file" }
}
& node.exe @flags (Join-Path $server 'serve.js')
exit $LASTEXITCODE
