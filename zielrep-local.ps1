param(
    [ValidateSet("start", "stop", "status")]
    [string]$Action = "start"
)

$ErrorActionPreference = "Continue"
$env:Path = [System.Environment]::GetEnvironmentVariable("Path", "Machine") + ";" + [System.Environment]::GetEnvironmentVariable("Path", "User")

$dockerExe        = "C:\Program Files\Docker\Docker\Docker Desktop.exe"
$infraDeployments = @("postgres-db-deployment", "redis-deployment", "kafka")
$configDeployment = "config-server-deployment"
$stdServices      = @(
    "config-server-deployment",
    "auth-service-deployment",
    "catalog-service-deployment",
    "session-service-deployment",
    "api-gateway-deployment"
)
$appDeployments   = @(
    "auth-service-deployment",
    "catalog-service-deployment",
    "workout-service-deployment",
    "session-service-deployment",
    "api-gateway-deployment"
)

function Show-Status {
    Write-Host "`n--- Estado de Pods (namespace: default) ---" -ForegroundColor Cyan
    kubectl get pods

    Write-Host "`n--- Estado del Tunel Cloudflare ---" -ForegroundColor Cyan
    cloudflared tunnel info zielrep-local

    Write-Host "`n--- Consumo de Memoria WSL2 ---" -ForegroundColor Cyan
    Get-Process vmmemWSL -ErrorAction SilentlyContinue |
        Select-Object Name, @{Name = "RAM_GB"; Expression = { [math]::Round($_.WorkingSet64 / 1GB, 2) } }
}

switch ($Action) {
    "start" {
        Write-Host "[0/6] Verificando Docker Desktop y Kubernetes..." -ForegroundColor Yellow
        kubectl get nodes 2>$null | Out-Null
        if ($LASTEXITCODE -ne 0) {
            if (-not (Get-Process "Docker Desktop" -ErrorAction SilentlyContinue)) {
                if (Test-Path $dockerExe) {
                    Write-Host "      Iniciando Docker Desktop..." -ForegroundColor DarkGray
                    Start-Process $dockerExe
                } else {
                    Write-Error "No se encontro Docker Desktop en $dockerExe"
                    exit 1
                }
            }
            Write-Host "      Esperando a que el cluster de Kubernetes este listo..." -ForegroundColor DarkGray
            do {
                Start-Sleep -Seconds 5
                kubectl get nodes 2>$null | Out-Null
            } while ($LASTEXITCODE -ne 0)
        }

        Write-Host "      Esperando a que NGINX Ingress y su webhook esten listos..." -ForegroundColor DarkGray
        kubectl wait --namespace ingress-nginx --for=condition=ready pod --selector=app.kubernetes.io/component=controller --timeout=120s 2>$null | Out-Null
        Start-Sleep -Seconds 5

        Write-Host "[1/6] Aplicando manifiestos base y limpiando HPAs..." -ForegroundColor Yellow
        kubectl apply -f .\k8s\ 2>$null | Out-Null
        if ($LASTEXITCODE -ne 0) {
            Start-Sleep -Seconds 8
            kubectl apply -f .\k8s\ | Out-Null
        }
        kubectl delete hpa --all --ignore-not-found | Out-Null
        kubectl scale deployment --all --replicas=0 | Out-Null
        Start-Sleep -Seconds 3

        Write-Host "[2/6] Aplicando limites ligeros de JVM, CPU y RAM..." -ForegroundColor Yellow
        kubectl set env deployment $stdServices 'JAVA_TOOL_OPTIONS=-Xms128m -Xmx256m -XX:+UseSerialGC' | Out-Null
        kubectl set resources deployment $stdServices --requests=cpu=50m,memory=192Mi --limits=cpu=500m,memory=384Mi | Out-Null

        kubectl set env deployment workout-service-deployment 'JAVA_TOOL_OPTIONS=-Xms128m -Xmx320m -XX:+UseSerialGC' | Out-Null
        kubectl set resources deployment workout-service-deployment --requests=cpu=100m,memory=256Mi --limits=cpu=1000m,memory=512Mi | Out-Null

        $patchFile = "$env:TEMP\workout-probe-patch.json"
        '{"spec":{"template":{"spec":{"containers":[{"name":"workout-service","livenessProbe":{"initialDelaySeconds":120},"readinessProbe":{"initialDelaySeconds":60}}]}}}}' | Out-File -FilePath $patchFile -Encoding ascii
        kubectl patch deployment workout-service-deployment --patch-file $patchFile | Out-Null
        Remove-Item $patchFile -ErrorAction SilentlyContinue

        Write-Host "[3/6] Levantando infraestructura (PostgreSQL, Redis, Kafka)..." -ForegroundColor Yellow
        kubectl scale deployment $infraDeployments --replicas=1 | Out-Null
        foreach ($dep in $infraDeployments) {
            kubectl rollout status "deployment/$dep" --timeout=120s
        }

        Write-Host "[4/6] Levantando Config Server..." -ForegroundColor Yellow
        kubectl scale deployment $configDeployment --replicas=1 | Out-Null
        kubectl rollout status "deployment/$configDeployment" --timeout=120s

        Write-Host "[5/6] Levantando microservicios (1 replica cada uno)..." -ForegroundColor Yellow
        kubectl scale deployment $appDeployments --replicas=1 | Out-Null
        foreach ($dep in $appDeployments) {
            kubectl rollout status "deployment/$dep" --timeout=180s
        }

        Write-Host "[6/6] Conectando Ingress y Cloudflare Tunnel (https://api.zielrep.app)..." -ForegroundColor Yellow
        kubectl annotate ingress myfitness-ingress nginx.ingress.kubernetes.io/ssl-redirect="false" --overwrite | Out-Null

        $portListening = Get-NetTCPConnection -LocalPort 8080 -State Listen -ErrorAction SilentlyContinue
        if (-not $portListening) {
            Start-Process powershell -ArgumentList "-Command", "kubectl port-forward -n ingress-nginx svc/ingress-nginx-controller 8080:80" -WindowStyle Minimized
            Start-Sleep -Seconds 2
        }

        $tunnelRunning = Get-CimInstance Win32_Process | Where-Object {
            $_.Name -eq "cloudflared.exe" -and $_.CommandLine -like "*zielrep-local*"
        }
        if (-not $tunnelRunning) {
            Start-Process powershell -ArgumentList "-Command", "`$env:Path = [System.Environment]::GetEnvironmentVariable('Path','Machine') + ';' + [System.Environment]::GetEnvironmentVariable('Path','User'); cloudflared tunnel run zielrep-local" -WindowStyle Minimized
            Start-Sleep -Seconds 5
        }

        Write-Host "`nVerificando endpoint publico..." -ForegroundColor Green
        curl.exe -s https://api.zielrep.app/actuator/health
        Write-Host "`n"
        Show-Status
    }

    "stop" {
        Write-Host "[1/3] Cerrando Cloudflare Tunnel y port-forward..." -ForegroundColor Yellow
        Get-CimInstance Win32_Process | Where-Object {
            ($_.Name -eq "kubectl.exe" -and $_.CommandLine -like "*port-forward*ingress-nginx-controller*8080:80*") -or
            ($_.Name -eq "cloudflared.exe" -and $_.CommandLine -like "*zielrep-local*")
        } | ForEach-Object {
            Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue
        }

        Write-Host "[2/3] Escalando deployments a 0..." -ForegroundColor Yellow
        kubectl scale deployment --all --replicas=0 2>$null | Out-Null
        Start-Sleep -Seconds 3

        Write-Host "[3/3] Cerrando Docker Desktop y WSL2 para liberar toda la RAM..." -ForegroundColor Yellow
        Stop-Process -Name "Docker Desktop" -Force -ErrorAction SilentlyContinue
        wsl --shutdown
        Write-Host "`nZielRep y Docker Desktop detenidos. RAM liberada por completo." -ForegroundColor Green
    }

    "status" {
        Show-Status
    }
}