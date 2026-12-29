# FunAuction

FunAuction is a Paper auction-house plugin for FunSMP.

## Features
- Browse active listings, filter by category, search, and confirm purchases through server-side validated GUIs.
- List held items with configurable prices, expiry and per-player limits.
- Cancel your own active listings; expired/cancelled items are queued for delivery.
- SQLite persistence for listings, purchase history and item deliveries.
- Vault economy integration, MiniMessage branding and configurable messages.

## Requirements
- Paper 26.4.1
- Java 25
- Maven 3.9+
- Vault and a Vault-compatible economy provider (for purchases)

## Installation
1. Build with `mvn -B clean verify`.
2. Copy `target/FunAuction.jar` into the Paper server's `plugins` directory.
3. Install Vault and configure an economy provider.
4. Start the server and edit `plugins/FunAuction/config.yml` and `messages.yml`.

## Commands
| Command | Description |
|---|---|
| `/ah` | Open the auction house |
| `/ah sell <price>` | List the item in your main hand |
| `/ah search <term>` | Search listings by seller, material or item type |
| `/ah category <name>` | Open a configured category (`blocks`, `ores`, `equipment`, `farming`) |
| `/ah listings` | Manage your active listings |
| `/ah history` | View your purchases |
| `/ah reload` | Reload configuration and messages |

## Permissions
- `funauction.use` — use the auction house
- `funauction.sell` — create listings
- `funauction.admin` — administrative permission node
- `funauction.admin.reload` — reload configuration

## Configuration
Edit `config.yml` for listing duration, listing limits, fee percentage, shulker policy, GUI settings and categories. Edit `messages.yml` for MiniMessage text and the branded prefix. SQLite data is stored in `plugins/FunAuction/auctions.db`.

## Build
```bash
mvn -B clean verify
```
GitHub Actions builds on pushes to `main` and `develop`, pull requests to `main`, and manual dispatch. The `FunAuction` artifact is retained for 14 days.
