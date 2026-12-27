# PC save sync

Keeps the saves of a custom game the same on your PC and phone. Saves stay where each game puts them.
The phone checks before a game starts and after it closes, over your home network or Tailscale.
The PC has to be on. If it is not, the next launch syncs.

## PC (needs Python 3.9+)

1. Find the game's save folder (PCGamingWiki lists it for most games).
2. `python pc_sync_server.py add nine "9-nine" "%APPDATA%\the\save\folder"`
   For saves inside the game folder, use `"%GAME%\savedata" --game-dir "Z:\path\to\game"`.
3. `python pc_sync_server.py phone nine http://PC-LAN-IP:47800 http://PC-TAILSCALE-IP:47800`
4. `python pc_sync_server.py serve` (allow it through Windows Firewall on private networks).

## Phone

Copy the `pcsync.json` from step 3 into that game's folder (the one added to GameNative as a custom game).

## Limits

- Close the game on the PC before playing on the phone.
- Files only. Saves kept in the Windows registry are not synced.
- Deleting a save on one side does not delete it on the other.
- Custom games running under Wine only, not GameNative's web (HTML5) mode.
- On the LAN the connection is plain HTTP. Do not forward the port to the internet; use Tailscale when away.
- Replaced files are backed up: on the PC in `pc-sync/backups`, on the phone in the app's private storage.
