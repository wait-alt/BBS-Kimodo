param(
    [Parameter(Mandatory = $true)][string]$BasePython,
    [string]$Environment = "",
    [string]$KimodoRoot = "",
    [switch]$NativePostprocess,
    [switch]$LocalNF4
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path $PSScriptRoot -Parent
if (!$Environment) { $Environment = Join-Path $projectRoot ".venv-kimodo" }
if (!$KimodoRoot) { $KimodoRoot = Join-Path $projectRoot "kimodo-main" }
if (!(Test-Path -LiteralPath (Join-Path $KimodoRoot "pyproject.toml"))) { throw "Kimodo source is missing: $KimodoRoot" }
& $BasePython -c "import sys; assert (3, 10) <= sys.version_info < (3, 14), 'Use Python 3.10..3.13'"
if ($LASTEXITCODE -ne 0) { throw "Unsupported base Python" }
$inferencePython = Join-Path $Environment "Scripts/python.exe"
if (!(Test-Path -LiteralPath $inferencePython)) {
    & $BasePython -m venv $Environment
    if ($LASTEXITCODE -ne 0) { throw "Virtual environment creation failed" }
}

function Invoke-Pip([string[]]$Arguments) {
    & $inferencePython -m pip @Arguments --timeout 60 --disable-pip-version-check
    if ($LASTEXITCODE -ne 0) { throw "pip failed; fix connectivity and rerun this script" }
}

Invoke-Pip @("install", "--upgrade", "pip")
# Reuse the pinned CUDA build instead of downloading the large wheel on every rerun.
$pythonTag = & $inferencePython -c "import struct, sys; assert sys.platform == 'win32' and struct.calcsize('P') == 8; print('cp' + str(sys.version_info.major) + str(sys.version_info.minor))"
if ($LASTEXITCODE -ne 0) { throw "Use 64-bit Windows Python" }
$torchWheel = "https://download.pytorch.org/whl/cu126/torch-2.7.1%2Bcu126-$pythonTag-$pythonTag-win_amd64.whl"
& $inferencePython -c "from importlib.metadata import distributions; import sys; sys.exit(not any(d.name == 'torch' and d.version == '2.7.1+cu126' for d in distributions()))"
if ($LASTEXITCODE -ne 0) { Invoke-Pip @("install", $torchWheel, "--resume-retries", "5") }
else { Write-Host "Reusing torch 2.7.1+cu126" }
$previousSkip = $env:SKIP_MOTION_CORRECTION_IN_SETUP
try {
    if (!$NativePostprocess) { $env:SKIP_MOTION_CORRECTION_IN_SETUP = "1" }
    else { Remove-Item Env:SKIP_MOTION_CORRECTION_IN_SETUP -ErrorAction SilentlyContinue }
    Invoke-Pip @("install", "-e", $KimodoRoot)
} finally {
    $env:SKIP_MOTION_CORRECTION_IN_SETUP = $previousSkip
}
$doctorArguments = @("-B", (Join-Path $projectRoot "bridge/inference_environment.py"), "--output", (Join-Path $projectRoot "runtime/environment.json"))
if ($LocalNF4) {
    Invoke-Pip @("install", "bitsandbytes==0.49.2")
    $doctorArguments += "--local-nf4"
}
if ($NativePostprocess) { $doctorArguments += "--postprocess" }
& $inferencePython @doctorArguments
if ($LASTEXITCODE -ne 0) { throw "Dependency import check failed; see runtime/environment.json" }
& $inferencePython -m pip check
if ($LASTEXITCODE -ne 0) { throw "Dependency consistency check failed" }
& $inferencePython -m pip freeze | Set-Content -LiteralPath (Join-Path $projectRoot "runtime/installed-requirements.txt") -Encoding ascii
Write-Host "Dependencies installed. Weights and HF permissions are separate. Start bridge/start_bridge.ps1 using $inferencePython"
