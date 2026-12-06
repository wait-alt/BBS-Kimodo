param(
    [string]$Python = "",
    [int]$Port = 8765,
    [ValidateSet("auto", "cpu")][string]$Device = "auto",
    [string]$KimodoRoot = (Join-Path (Split-Path $PSScriptRoot -Parent) "kimodo-main"),
    [ValidateSet("cpu", "cuda", "auto")][string]$TextEncoderDevice = "cpu",
    [string]$ModelsDir = (Join-Path (Split-Path $PSScriptRoot -Parent) "runtime/models"),
    [ValidateSet("auto", "rotations", "positions")][string]$RetargetMode = "auto",
    [switch]$EnablePostprocess
)

$ErrorActionPreference = "Stop"
if (!$Python) {
    $Python = Join-Path (Split-Path $PSScriptRoot -Parent) ".venv-kimodo/Scripts/python.exe"
    if (!(Test-Path -LiteralPath $Python)) { throw "Run tools/setup_inference.ps1 first, or specify -Python <inference-python>" }
}
if (!(Test-Path -LiteralPath (Join-Path $KimodoRoot "kimodo/scripts/generate.py"))) { throw "Specify -KimodoRoot <Kimodo-source-directory>" }
& $Python -c "import sys, numpy, scipy; assert sys.version_info >= (3, 10), 'Python 3.10+ required'"
if ($LASTEXITCODE -ne 0) { throw "Use Python 3.10+ with bridge/requirements.txt installed" }
$env:TEXT_ENCODER_DEVICE = $TextEncoderDevice
$env:TEXT_ENCODER_MODE = "local"
$serverArguments = @("-B", "$PSScriptRoot/server.py", "--port", $Port, "--device", $Device, "--kimodo-root", $KimodoRoot, "--model", "kimodo-soma-rp-v1", "--models-dir", $ModelsDir)
$serverArguments += @("--retarget-mode", $RetargetMode)
if (!$EnablePostprocess) { $serverArguments += "--no-postprocess" }
Write-Host "Official encoder device: $TextEncoderDevice; local NF4 uses CUDA pre-encoding; native postprocess: $($EnablePostprocess.IsPresent); retarget: $RetargetMode"
& $Python @serverArguments
exit $LASTEXITCODE
