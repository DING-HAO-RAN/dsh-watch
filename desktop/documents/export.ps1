param([string]$Source, [string]$Destination)
$ErrorActionPreference = 'Stop'
$kind = switch -Regex ([IO.Path]::GetExtension($Source)) {
    '^\.(docx?|rtf)$' { 'Word' }
    '^\.xlsx?$' { 'Excel' }
    '^\.pptx?$' { 'PowerPoint' }
    default { throw 'Unsupported document' }
}
$app = New-Object -ComObject "$kind.Application"
$document = $null
$security = $app.AutomationSecurity
try {
    $app.AutomationSecurity = 3
    switch ($kind) {
        Word {
            $app.DisplayAlerts = 0
            $links = $app.Options.UpdateLinksAtOpen
            $app.Options.UpdateLinksAtOpen = $false
            $document = $app.Documents.Open($Source, $false, $true, $false)
            $document.ExportAsFixedFormat($Destination, 17)
        }
        Excel {
            $app.DisplayAlerts = $false
            $app.EnableEvents = $false
            $document = $app.Workbooks.Open($Source, 0, $true)
            $document.ExportAsFixedFormat(0, $Destination)
        }
        PowerPoint {
            $document = $app.Presentations.Open($Source, -1, 0, 0)
            $document.SaveAs($Destination, 32)
        }
    }
} finally {
    if ($document) {
        if ($kind -eq 'PowerPoint') { $document.Close() }
        else { $document.Close($false) }
    }
    if ($null -ne $links) { $app.Options.UpdateLinksAtOpen = $links }
    $app.AutomationSecurity = $security
    if ($kind -ne 'PowerPoint') { $app.Quit() }
    [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($app)
}
