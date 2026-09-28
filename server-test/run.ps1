param(
    [string]$NpmCli
)

$ErrorActionPreference = 'Stop'
$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$cacheDir = Join-Path $projectRoot 'build/server-test'
$serverDir = Join-Path $cacheDir 'server'
$paperJar = Join-Path $cacheDir 'paper-1.21-130.jar'
$paperHash = 'AB9BB1AFC3CEA6978A0C03CE8448AA654FE8A9C4DDDF341E7CBDA1B0EDAA73F5'
$paperUrl = 'https://fill-data.papermc.io/v1/objects/ab9bb1afc3cea6978a0c03ce8448aa654fe8a9c4dddf341e7cbda1b0edaa73f5/paper-1.21-130.jar'
$aliasDrive = 'S:'
$serverProcess = $null
$stdoutTask = $null
$stderrTask = $null
$aliasCreated = $false
$oldBotPort = $env:BOT_PORT

try {
    if (Test-Path "$aliasDrive\") {
        throw "$aliasDrive is already in use; choose a free drive for the test alias."
    }
    & subst $aliasDrive $projectRoot
    if ($LASTEXITCODE -ne 0) { throw 'Could not create the ASCII path alias required by Gradle.' }
    $aliasCreated = $true

    Push-Location "$aliasDrive\"
    try {
        & .\gradlew.bat build reobfJar serverTestProbeJar --console=plain
        if ($LASTEXITCODE -ne 0) { throw 'Gradle build or unit tests failed.' }
    } finally {
        Pop-Location
    }

    $node = (Get-Command node -ErrorAction Stop).Source
    $npmCommand = Get-Command npm.cmd,npm -ErrorAction SilentlyContinue | Select-Object -First 1
    if (!$NpmCli -and !$npmCommand) {
        $bootstrapDir = Join-Path $cacheDir 'npm-bootstrap'
        $npmArchive = Join-Path $bootstrapDir 'npm-11.6.2.tgz'
        $NpmCli = Join-Path $bootstrapDir 'package/bin/npm-cli.js'
        New-Item -ItemType Directory -Force -Path $bootstrapDir | Out-Null
        if (!(Test-Path $NpmCli)) {
            Write-Host 'Bootstrapping npm 11.6.2...'
            Invoke-WebRequest -Uri 'https://registry.npmjs.org/npm/-/npm-11.6.2.tgz' -OutFile $npmArchive
            if ((Get-FileHash $npmArchive -Algorithm SHA512).Hash -ne 'EE22B335FCBC95662CDF3AB8A053DAF045D9CF9C6DF6040D28965ABB707512B2C16FA6C5EEC049D34C74F78F390CEBD14F697919EADB97756564D4F9ECCC4954') {
                throw 'npm bootstrap failed SHA-512 verification.'
            }
            & tar -xzf $npmArchive -C $bootstrapDir
            if ($LASTEXITCODE -ne 0) { throw 'Could not extract npm.' }
        }
    }
    Push-Location $PSScriptRoot
    try {
        if ($NpmCli) {
            & $node $NpmCli ci --no-audit --no-fund
        } else {
            & $npmCommand.Source ci --no-audit --no-fund
        }
        if ($LASTEXITCODE -ne 0) { throw 'npm ci failed.' }
    } finally {
        Pop-Location
    }

    New-Item -ItemType Directory -Force -Path $serverDir | Out-Null
    if (!(Test-Path $paperJar) -or (Get-FileHash $paperJar -Algorithm SHA256).Hash -ne $paperHash) {
        Write-Host 'Downloading Paper 1.21 build 130...'
        Invoke-WebRequest -Uri $paperUrl -OutFile $paperJar -Headers @{ 'User-Agent' = 'ShulkerBoxOpener-server-test/1.0' }
    }
    if ((Get-FileHash $paperJar -Algorithm SHA256).Hash -ne $paperHash) {
        throw 'Paper download failed SHA-256 verification.'
    }

    $pluginsDir = Join-Path $serverDir 'plugins'
    New-Item -ItemType Directory -Force -Path $pluginsDir | Out-Null
    Copy-Item $paperJar (Join-Path $serverDir 'paper.jar') -Force
    Copy-Item (Join-Path $projectRoot 'build/libs/shulkerboxopener-1.2.0-reobf.jar') (Join-Path $pluginsDir 'ShulkerBoxOpener.jar') -Force
    Copy-Item (Join-Path $cacheDir 'ShulkerBoxOpenerServerProbe.jar') (Join-Path $pluginsDir 'ShulkerBoxOpenerServerProbe.jar') -Force
    $auditFile = Join-Path $pluginsDir 'ShulkerBoxOpener/audit.jsonl'
    if (Test-Path $auditFile) { Remove-Item -LiteralPath $auditFile -Force }

    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    $listener.Start()
    $port = $listener.LocalEndpoint.Port
    $listener.Stop()
    Set-Content -Path (Join-Path $serverDir 'eula.txt') -Value 'eula=true' -Encoding ascii
    @(
        'server-ip=127.0.0.1'
        "server-port=$port"
        'online-mode=false'
        'enforce-secure-profile=false'
        'spawn-protection=0'
        'view-distance=2'
        'simulation-distance=2'
        'max-players=2'
        'spawn-monsters=false'
        'spawn-animals=false'
        'level-name=server-test-world'
    ) | Set-Content -Path (Join-Path $serverDir 'server.properties') -Encoding ascii

    $java = (Get-Command java -ErrorAction Stop).Source
    $start = [System.Diagnostics.ProcessStartInfo]::new()
    $start.FileName = $java
    $start.WorkingDirectory = "$aliasDrive\build\server-test\server"
    foreach ($argument in @('-Xms512M', '-Xmx1G', '-jar', 'paper.jar', 'nogui')) {
        [void]$start.ArgumentList.Add($argument)
    }
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardInput = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    Write-Host "Starting isolated Paper server on 127.0.0.1:$port ..."
    $serverProcess = [System.Diagnostics.Process]::Start($start)
    $stdoutTask = $serverProcess.StandardOutput.ReadToEndAsync()
    $stderrTask = $serverProcess.StandardError.ReadToEndAsync()

    $deadline = [DateTime]::UtcNow.AddMinutes(6)
    $ready = $false
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($serverProcess.HasExited) { throw 'Paper exited before its port opened.' }
        $client = [System.Net.Sockets.TcpClient]::new()
        try {
            $connect = $client.BeginConnect('127.0.0.1', $port, $null, $null)
            if ($connect.AsyncWaitHandle.WaitOne(500)) {
                try { $client.EndConnect($connect); $ready = $true } catch { }
            }
        } finally {
            $client.Dispose()
        }
        if ($ready) { break }
        Start-Sleep -Milliseconds 500
    }
    if (!$ready) { throw 'Paper did not start within six minutes.' }

    $env:BOT_PORT = [string]$port
    Push-Location $PSScriptRoot
    try {
        & $node bot.mjs
        if ($LASTEXITCODE -ne 0) { throw 'Live server scenarios failed.' }
    } finally {
        Pop-Location
    }
    if (!(Test-Path $auditFile)) { throw 'The deliberate incident produced no audit log.' }
    $incidentLines = @(Get-Content -LiteralPath $auditFile | Where-Object { $_.Trim() })
    if ($incidentLines.Count -ne 1) { throw "Expected one deliberate incident, found $($incidentLines.Count)." }
    $incident = $incidentLines[0] | ConvertFrom-Json -AsHashtable
    $stoneLoss = @($incident.observedDelta | Where-Object {
        $_.amount -eq -1 -and $_.item.material -eq 'minecraft:stone'
    }).Count -eq 1
    $failureStep = @($incident.operation.stages | Where-Object {
        $_ -eq 'failed:click-precondition-failed'
    }).Count -eq 1
    if ($incident.reason -ne 'click-precondition-failed' -or
            $incident.operation.event -ne 'InventoryClickEvent' -or
            $incident.operation.rawSlot -ne 0 -or
            $incident.observedOutcome -ne 'LOSS_OBSERVED' -or
            @($incident.recentOperations).Count -lt 2 -or
            $incident.recentOperations[0].sourceNbtSha256.Length -ne 64 -or
            @($incident.pluginCallPath).Count -lt 1 -or
            !$stoneLoss -or !$failureStep -or
            !$incident.expectedSource.nbtBase64 -or !$incident.actualSource.nbtBase64) {
        throw 'The incident log is missing its path, item delta, or full NBT.'
    }
    [void][Convert]::FromBase64String($incident.expectedSource.nbtBase64)
    [void][Convert]::FromBase64String($incident.actualSource.nbtBase64)
    Write-Host 'PASS: deliberate loss incident logged with event path and full item NBT.'
    Write-Host 'PASS: Gradle tests and live Paper scenarios.'
} catch {
    Write-Error $_
    exit 1
} finally {
    if ($serverProcess) {
        try {
            if (!$serverProcess.HasExited) {
                $serverProcess.StandardInput.WriteLine('stop')
                $serverProcess.StandardInput.Flush()
                if (!$serverProcess.WaitForExit(30000)) {
                    $serverProcess.Kill($true)
                    [void]$serverProcess.WaitForExit(10000)
                }
            }
            $output = if ($stdoutTask) { $stdoutTask.GetAwaiter().GetResult() } else { '' }
            $errors = if ($stderrTask) { $stderrTask.GetAwaiter().GetResult() } else { '' }
            Set-Content -Path (Join-Path $cacheDir 'last-server.log') -Value ($output + [Environment]::NewLine + $errors)
            if ($errors) { Write-Host $errors }
        } catch {
            Write-Warning "Could not collect server output: $_"
        }
        $serverProcess.Dispose()
    }
    $env:BOT_PORT = $oldBotPort
    if ($aliasCreated) { & subst $aliasDrive /D | Out-Null }
}
