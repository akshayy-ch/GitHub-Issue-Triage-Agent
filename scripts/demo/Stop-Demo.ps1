param([ValidateSet('Preview','Functional')][string]$Mode = 'Preview')
$ErrorActionPreference = 'Stop'
if ($Mode -eq 'Preview') {
    node "$PSScriptRoot/preview.cjs" stop
} else {
    python "$PSScriptRoot/functional.py" stop
}
if ($LASTEXITCODE) { throw "Could not stop the $Mode demo." }
