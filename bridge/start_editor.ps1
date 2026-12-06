param(
    [string]$Python,
    [string]$KimodoRoot,
    [string]$ModelsDir,
    [int]$Port = 18080,
    [int]$ControlPort = 8766
)
$ErrorActionPreference = "Stop"
$editorRoot = Split-Path $PSScriptRoot -Parent
if (!$Python) {
    $Python = Join-Path $editorRoot '.venv-kimodo/Scripts/python.exe'
    if (!(Test-Path -LiteralPath $Python)) { $Python = Join-Path (Split-Path (Split-Path $editorRoot -Parent) -Parent) '.venv-kimodo/Scripts/python.exe' }
}
if (!$KimodoRoot) { $KimodoRoot = Join-Path $editorRoot 'kimodo-main' }
if (!$ModelsDir) {
    $ModelsDir = Join-Path $editorRoot 'runtime/models'
    if (!(Test-Path -LiteralPath $ModelsDir)) { $ModelsDir = Join-Path (Split-Path (Split-Path $editorRoot -Parent) -Parent) 'runtime/models' }
}
if (!(Test-Path -LiteralPath $Python)) { throw 'Specify -Python <prepared Python 3.12>' }
if (!(Test-Path -LiteralPath (Join-Path $KimodoRoot 'kimodo/demo/app.py'))) { throw 'Specify -KimodoRoot <patched Kimodo source>' }
& $Python -B "$PSScriptRoot/native_editor.py" --kimodo-root $KimodoRoot --models-dir $ModelsDir --exports-dir "$PSScriptRoot/editor_exports" --port $Port --control-port $ControlPort
exit $LASTEXITCODE
