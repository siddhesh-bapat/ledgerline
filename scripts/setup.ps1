# Creates .env with random secrets. Leaves an existing .env alone.
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$target = Join-Path $root '.env'
if (Test-Path $target) { '.env already exists, nothing to do'; exit 0 }
$random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$lines = foreach ($line in Get-Content (Join-Path $root '.env.example')) {
    if ($line -and -not $line.StartsWith('#')) {
        $bytes = New-Object byte[] 20
        $random.GetBytes($bytes)
        $line + (($bytes | ForEach-Object { $_.ToString('x2') }) -join '')
    }
}
# No BOM and LF endings: Docker Compose reads this file.
[System.IO.File]::WriteAllText($target, ($lines -join "`n") + "`n")
'Created .env. The dashboard will ask for ADMIN_API_KEY:'
$lines | Where-Object { $_.StartsWith('ADMIN_API_KEY=') }
