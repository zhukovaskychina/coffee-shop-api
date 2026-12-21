param(
    [string]$BaseUrl = 'http://127.0.0.1:8080',
    [string]$RunId = [guid]::NewGuid().ToString()
)

$ErrorActionPreference = 'Stop'
$api = "$BaseUrl/api/v1"
$fixture = Get-Content -Raw -Encoding UTF8 -LiteralPath "$PSScriptRoot/../src/test/resources/reference_fixtures.json" | ConvertFrom-Json
$cart = $fixture.createOrderRequest | ConvertTo-Json -Depth 5 -Compress
$basic = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('owner:coffee-demo'))

function Send-CoffeeRequest([string]$Url, [string]$Key, [string]$Body) {
    Invoke-RestMethod -Method Post -Uri $Url -ContentType 'application/json' -Headers @{'Idempotency-Key'=$Key} -Body $Body
}

$menu = Invoke-RestMethod "$api/menu"
$order = Send-CoffeeRequest "$api/orders" "order-$RunId" $cart
if ($order.totalMinor -ne 1150 -or $order.status -ne 'PENDING_PAYMENT') { throw 'Unexpected quote' }

$url = "$api/orders/$($order.id)"
$decline = Send-CoffeeRequest "$url/payments/mock" "decline-$RunId" '{"outcome":"DECLINE"}'
if ($decline.outcome -ne 'DECLINED' -or $decline.order.status -ne 'PENDING_PAYMENT') { throw 'Unexpected decline' }

$paid = Send-CoffeeRequest "$url/payments/mock" "approve-$RunId" '{"outcome":"APPROVE"}'
$retry = Send-CoffeeRequest "$url/payments/mock" "retry-$RunId" '{"outcome":"APPROVE"}'
$confirmed = Invoke-RestMethod $url
$receipt = Invoke-RestMethod "$url/receipt"
$queue = Invoke-RestMethod "$api/owner/orders?status=PAID" -Headers @{Authorization="Basic $basic"}
$after = Invoke-RestMethod "$api/menu"

if ($paid.outcome -ne 'APPROVED' -or $confirmed.status -ne 'PAID' -or
    $retry.order.paidAt -ne $paid.order.paidAt -or $receipt.totalMinor -ne 1150 -or
    $receipt.orderNumber -ne $order.orderNumber -or $receipt.paidAt -ne $confirmed.paidAt -or
    @($queue.orders | Where-Object { $_.id -eq $order.id }).Count -ne 1) {
    throw 'Payment, receipt or queue verification failed'
}

[pscustomobject]@{
    runId = $RunId
    id = $order.id
    orderNumber = $receipt.orderNumber
    status = $confirmed.status
    totalMinor = $receipt.totalMinor
    paidAt = $receipt.paidAt
    before = $menu.items.availableStock -join ','
    after = $after.items.availableStock -join ','
    queueSize = $queue.orders.Count
}
