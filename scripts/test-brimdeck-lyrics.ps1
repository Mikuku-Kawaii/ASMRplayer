# Called by the isolated Rust compatibility test. Uses the local parser and
# watcher directly, without starting BrimDeck or contacting lyrics providers.
param([Parameter(Mandatory)][string]$Core, [Parameter(Mandatory)][string]$Fixture)
$ErrorActionPreference = 'Stop'
Add-Type -Path $Core
$index = Join-Path $Fixture 'local-lyrics.json'
$file = Join-Path $Fixture 'live_lyrics/ASMR Player.lrc'
$library = [BrimDeck.Core.LocalLyricsLibrary]::new($index, $null, $true)
$track = [BrimDeck.Core.MediaTrack]::new()
$track.Title = '01. Sample [stereo]'
$track.Artist = 'Voice / Test'
$track.End = [timespan]::FromSeconds(65.12)

function Read-FixtureLyrics {
    $entry = $library.Find($track)
    if (-not $entry) { throw 'Expected a match for the Windows media metadata' }
    [BrimDeck.Core.LocalLyricFiles]::Load($entry.Path, $track.Duration.TotalSeconds, 'local')
}

function Wait-FixtureUpdate([long]$Previous) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while ($library.ChangeVersion -eq $Previous) {
        if ($timer.Elapsed.TotalSeconds -gt 8) { throw 'The lyric watcher did not refresh' }
        Start-Sleep -Milliseconds 100
    }
    $library.WaitIdle()
}

try {
    $library.Start([timespan]::Zero)
    $library.WaitIdle()
    $lyrics = Read-FixtureLyrics
    if (-not $lyrics.Synced -or $lyrics.Lines.Count -ne 2 -or $lyrics.Lines[0].Text -ne 'テストです / 测试字幕' -or
        $lyrics.Lines[0].Seconds -ne 1.25 -or $lyrics.Lines[1].Seconds -ne 5.83) { throw 'Unexpected first document' }
    $track.End = [timespan]::FromSeconds(120)
    if ($library.Find($track)) { throw 'Matched the wrong duration' }
    $track.End = [timespan]::FromSeconds(65.12)
    $previous = $library.ChangeVersion
    [IO.File]::Move((Join-Path $Fixture 'replacement'), $file, $true)
    Wait-FixtureUpdate $previous
    if ((Read-FixtureLyrics).Lines[0].Text -ne '测试字幕') { throw 'Old text after replacement' }
    $previous = $library.ChangeVersion
    [IO.File]::Move($file, (Join-Path $Fixture 'withdrawn'))
    Wait-FixtureUpdate $previous
    if ($library.Find($track)) { throw 'Stale lyrics after removing the active track' }
    Write-Output 'BrimDeck matched the LRC, parsed times, rejected a duration mismatch, reloaded and removed the current lyrics.'
} finally {
    $library.Dispose()
}
