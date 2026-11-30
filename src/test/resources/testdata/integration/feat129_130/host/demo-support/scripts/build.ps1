param(
    [string]$SolutionRoot,
    [string]$MavenRepository = $env:SUT_M2_REPO
)
$ErrorActionPreference = 'Stop'
$assetRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../..'))
if (-not $SolutionRoot) {
    $repoRoot = [System.IO.Path]::GetFullPath((Join-Path $assetRoot '../../../../../..'))
    $SolutionRoot = Join-Path (Split-Path $repoRoot -Parent) 'agent-solution'
}
if (-not $MavenRepository) {
    $MavenRepository = Join-Path $HOME '.m2/repository'
}
& python (Join-Path $assetRoot 'build-host.py') --solution $SolutionRoot --repository $MavenRepository --settings (Join-Path $assetRoot 'host/maven-settings.xml')
if ($LASTEXITCODE -ne 0) { throw 'Test host build failed' }
