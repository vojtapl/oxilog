# Recording format

One recording is one folder:

```
/storage/emulated/0/OxiLog/<yyyyMMdd_HHmmss>/       (folder name = phone-local start time)
  session.log
  summary.csv                                       (cache of the stats shown in the app; safe to delete)
  oximeter/oximeter_NNN_HHmmss.csv                  parameter rows, ~1 per second
  oximeter/oximeter_wave_NNN_HHmmss.csv             pleth waveform, ~10 rows per second
```

Without "all files access" the same layout is created under the app's own folder,
`Android/data/cz.oxilog.app/files/OxiLog/`.

All timestamps come from the phone clock. `epoch_ms` is milliseconds since 1970-01-01 UTC, taken
when the frame arrived over Bluetooth (jitter of a few tens of ms).

## Files are written as data arrives

Every line is flushed to the operating system when it is written, and the file is synced to flash
every 30 s. A crash, a killed app or a dead phone loses at most the last few seconds. The last line
of a file can be cut off; readers should skip lines that do not parse.

CSV files start a new chunk every 15 minutes (`NNN` = 000, 001, …; `HHmmss` = chunk start time).
If the app is restarted during a recording, numbering continues after the existing chunks, so
nothing is overwritten. Sort chunks by name, or rows by `epoch_ms`.

## `oximeter_NNN_HHmmss.csv`

`epoch_ms,time,spo2,pulse_bpm,pi,battery_pct,battery_state,state,motion_vector,steps,raw_frame_hex`

| column | meaning |
|---|---|
| `time` | the same instant as ISO 8601 with offset, for reading by eye |
| `spo2` | %, valid 1..100; 0 = no reading |
| `pulse_bpm` | valid 1..300 |
| `pi` | perfusion index in device units, apparently 0.1 % per count (not documented by the maker) |
| `battery_pct` | despite the name: battery **level 0..3** |
| `state` | flag byte: bit 1 (value 2) = probe off / no finger, bit 2 (value 4) = searching for pulse |
| `battery_state`, `motion_vector`, `steps` | always 0 for the PF-10AW |
| `raw_frame_hex` | the complete frame as received, for re-decoding offline |

A row is a real measurement only if `state & 6 == 0` and `spo2`, `pulse_bpm` are in range.

## `oximeter_wave_NNN_HHmmss.csv`

`epoch_ms,spo2,pulse_bpm,pi,battery_pct,state,n_samples,samples`

`samples` holds `n_samples` (5) waveform values 0..127, space separated: the photoplethysmogram at
about 50 Hz. The other columns repeat the last parameter row and are not new measurements.

Frames arrive in bursts, so do not use each row's `epoch_ms` as the exact time of its samples.
Assume a steady ~50 Hz sample clock and re-anchor it to arrival times over longer windows.

The device scales the waveform automatically, so its amplitude is not a measure of perfusion; use
`pi` for that.

## `session.log`

One line per event: `<ISO time> [tag] message`, tags `service`, `oximeter`, `storage`. It records
start and end of the recording and why it ended, every connect, disconnect (with the raw Android
status code) and reconnect, and every new chunk file. Use it to explain gaps in the data.

Gaps are normal: finger out, hand movement, Bluetooth drops, the oximeter switching off. Treat
missing data as missing, not as an event.
