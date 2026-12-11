# Distributed Chunk Generation (DCG) サーバー管理者ガイド

**Distributed Chunk Generation (`dcg`)** は、Minecraft 1.20.1 (Forge 47.4.x) のマルチサーバーにおける **ワールド読み込み・チャンク生成の負荷を、参加プレイヤーの PC に分散する** ための Mod です。

> **重要（信頼の前提）**: この Mod は **身内・信頼できるコミュニティサーバー向け** です。ワーカーとして参加するクライアントには、ワールド生成のためにシード値（`level.dat`）とデータパックが配布されます。不特定多数が参加する公開サーバーでシード値を秘匿したい場合は、`b1.enabled = false` にして **機能 A（遠景 Blob キャッシュ配信）のみ** を使用してください。

---

## 1. 何が軽くなるのか（機能と効果の目安）

| 機能 | 仕組み | 期待できる効果（実測ベース） |
| --- | --- | --- |
| **機能 A：遠景 Blob キャッシュ** | プレイヤーの周囲を「演算範囲（シミュレーション距離）」と「見るだけの遠景」に分離し、遠景をサーバーのメモリに読み込まず圧縮済み Blob で配信。クライアント側にもキャッシュ | 描画距離 24 / シミュ距離 6 の場合、**サーバーの常駐チャンク数を約 90% 削減**（2,401 → 225 チャンク/人）。再接続・再訪時の遠景通信量を **最大約 97% 削減** |
| **機能 B1：探索時の分散生成** | プレイヤーの進行方向を予測し、最も重い地形骨格生成（`CARVERS` まで）をワーカー PC で先行計算して注入 | クリエイティブ飛行・エリトラ探索で **約 85〜87% のタスクが間に合い**、サーバー MSPT を **4〜10 ms** に抑制（JJThunder To The Max 等の激重データパックでも MSPT 11 ms 台を維持） |
| **機能 P：アイドル時事前生成** | プレイヤーが放置中・メニュー表示中などに、装飾（`FEATURES`）までをワーカー PC で自動事前生成 | ワーカーが毎秒 26〜29 チャンク生成している間も、**サーバー MSPT は 0.3〜1.0 ms**（ほぼ無負荷） |
| **仕上げ予算制御（§6B）** | サーバー側に残る最終化処理（装飾・光計算）の延長時間を 1 tick あたり既定 5 ms に制限 | 同時探索時でも **MSPT の急騰（ラグスパイク）を平準化** |

### できないこと（対象外）
- **エンティティ密集・大規模トラップ・レッドストーン回路** などのシミュレーション範囲内 tick 負荷は減らせません。
- **ワーカー参加者が 0 人** のときは、機能 B1 / P は動作せずバニラ通りサーバーが生成します（機能 A の遠景キャッシュはワーカー無しでも常に有効です）。

---

## 2. 導入手順

### 動作要件
- **Minecraft**: 1.20.1
- **Forge**: 47.4.x 以上（推奨: 47.4.29）
- **Java**: Java 17（サーバー・クライアントとも）

### サーバー側
1. `dcg-<version>.jar`（`*-unobfuscated.jar` **ではない** 本番 jar）をサーバーの `mods/` に配置します。
2. `server.properties` を推奨値に設定します（後述）。
3. サーバーを起動すると、`world/serverconfig/dcg-server.toml` が自動生成されます。

### クライアント側
1. 参加プレイヤー全員の `mods/` に同じ `dcg-<version>.jar` を入れてもらいます。
   - バニラクライアントの接続を許可したい場合は、`dcg-server.toml` の `general.requireClientMod = false` にします（ただしバニラクライアントには機能 A / B1 / P は効きません）。
2. データパック（例: JJThunder To The Max 等）は **サーバーの `world/datapacks/` だけ** に入れれば OK です。DCG が接続時にワーカーへ自動転送します。
3. ワールド生成に影響する **Forge Mod**（例: Biomes O' Plenty 等）を使う場合は、サーバーとクライアントの両方に入れてください。
4. プレイヤーが初めて DCG サーバーに接続すると、**初回だけ** バックグラウンドワーカー用の Minecraft EULA 同意画面が表示されます。同意すると裏で自動的にワーカーが導入・起動され、そのまま普通にプレイできます。

---

## 3. おすすめ設定

### `server.properties`（最重要！）
DCG の機能 A を最大限活かすには、**`view-distance` を大きく、`simulation-distance` を小さく** 設定します。

```properties
# プレイヤーに見せたい遠景の距離（機能 A の上限にもなる）
view-distance=20

# サーバーがメモリに常駐させてエンティティ演算を行う距離（負荷に合わせて 6〜8 推奨）
simulation-distance=6

# エリトラや高速移動でのキック防止
allow-flight=true
```

> `view-distance=20`, `simulation-distance=6` の場合、サーバーがメモリに読み込むのは半径 7 チャンク（約 225 チャンク）だけで、8〜20 チャンク目の遠景はすべてディスクの Blob から配信されます。

### `world/serverconfig/dcg-server.toml`

#### 通常サーバー向けの推奨設定
```toml
[general]
requireClientMod = true          # クライアントにも DCG を必須にする（バニラ許可なら false）
requireFingerprintMatch = false  # ワールド生成の一致を接続条件にするか（通常は false で OK。不一致クライアントはワーカーだけ自動無効化される）
lookaheadChunks = 6              # 配信距離のさらに何チャンク先まで B1 で先行生成するか
tileSize = 4                     # B1 の 1 タスクあたりのタイル幅（4 = 4x4 = 16チャンク）

[cache]
enabled = true
streamDistance = 20              # 遠景配信の最大距離（server.properties の view-distance 以下になる）
streamBytesPerSec = 2097152      # 1人あたりの遠景送信帯域上限（既定 2 MiB/s）

[b1]
enabled = true
horizonSec = 4                   # 移動予測の先行秒数
leaseMs = 8000                   # タスクのタイムアウト（通常は 5000〜8000 ms）
verifyRate = 0.03                # 複数ワーカー時の抜き打ち相互照合率（3%）

[pregen]
enabled = true                   # アイドル時事前生成
radius = 5000                    # 事前生成の半径（ブロック単位）
center = "spawn"                 # "spawn" または "x,z"（ブロック座標）
tileSize = 8                     # 事前生成のタイル幅（8x8 = 64チャンク）
leaseMs = 60000                  # 事前生成タスクのタイムアウト（60秒）

[finalize]
enabled = true
budgetMs = 5                     # tick 延長時の最終化予算（ms）
```

#### 激重ワールド生成 Mod / データパック（JJThunder To The Max 等）向けの調整
地形 1 チャンクの生成に通常の数倍〜十倍の時間がかかる環境では、タイムアウト（`expired`）を防ぐために以下を広げてください：

```toml
[b1]
leaseMs = 30000                  # 5000 ms のままだと重い地形で期限切れになりやすい

[pregen]
leaseMs = 180000                 # 装飾込みの 8x8 タイルが重い場合は 3 分程度に延長
```

また、ワールド生成設定ファイル（`config/*.toml` 等）をカスタマイズしている場合は、ワーカーにも同じ設定を送るために `general.worldgenConfigs` に相対パス（glob 可）を列挙してください：

```toml
[general]
worldgenConfigs = ["config/biomesoplenty/*.toml", "config/terralith.json"]
```

生成束に入れる設定ファイルは、送る前に自動で機密値を空にします（0.2.0 以降）。対象は `token`・`password`・`webhook`・`apiKey` などの名前を持つ値と、Discord の Webhook URL・Bot トークンです。ワールド生成の設定は変わりません。空にしたファイル名（値は出しません）はサーバーログの `[DCG] worldgen bundle: blanked ...` に出ます。

---

## 4. 管理コマンドと監視方法

### サーバー側コマンド（OP 権限）

| コマンド | 説明 |
| --- | --- |
| `/dcg stats` | MSPT・最悪 tick・メモリ・ロード中チャンク数・Blob・配信・タスク・事前生成・最終化予算を一覧表示 |
| `/dcg worker list` | 接続中ワーカーの一覧（認証結果、スレッド数、ベンチマーク速度、同時処理数、完了数、違反数） |
| `/dcg worker disable <player>` | 指定プレイヤーへのタスク配分を停止（問題が起きたときの切り離し用） |
| `/dcg worker enable <player>` | 停止したワーカーを再有効化 |
| `/dcg pregen start` / `pause` / `status` / `reset` | 事前生成の開始・一時停止・状況確認・進行位置リセット |
| `/dcg blob rebuild <半径>` | 実行者周囲の既存チャンクの遠景 Blob を作り直す（既存ワールドへの途中導入時に便利） |

### クライアント側コマンド（全プレイヤー）
- `/dcgc` — 自分の配信距離、ローカルキャッシュのヒット数、バックグラウンドワーカーの稼働状態（`INSTALLING` / `STARTING` / `ACCEPTED` 等）を表示します。

### `/dcg stats` の見方（健康診断）
```text
[DCG] mode=SERVER mspt=4.59 worst100=13.0ms heap=2167MB/8152MB
  minecraft:overworld loadedChunks=4140
  blobs: written=7492 unchanged=2230 failed=0 queued=0 avgRaw=33496B
  stream: sessions=1 manifest=4438 blobs=4228 bytes=22834KiB
  tasks: active=0 assigned=0 injected=488 (6508 chunks) rejected=0 expired=32 revoked=66 mismatch=0 notInjected={}
  pregen: on spiral=49 ring=4 active=0 retry=0 (finished)
  finalize: budget=5.0ms avgTick=4.8ms overrunTasks=56021 deferred=471
```
- **`mspt` / `worst100`**: 50 ms 未満なら 20 TPS 維持。`deferred` が増えていれば §6B の予算制御がラグスパイクを抑えている証拠です。
- **`rejected` / `mismatch`**: 正常時は **0**。もし `mismatch` が増える場合は、ワールド生成 Mod の設定漏れ（`worldgenConfigs`）や非決定的な Mod が入っている可能性があります。差分チャンクは `world/dcg/mismatch/` に自動保存されます。
- **`expired`**: 頻繁に増える場合は `b1.leaseMs` や `pregen.leaseMs` を大きくしてください。
- **`notInjected`**: 完了後に注入できなかった件数。正常時は空（`{}`）または極小です。

---

## 5. 運用上の注意・FAQ

### Q. 後から DCG を外してもワールドは壊れませんか？
**壊れません。** DCG がワールドに書き込むチャンクはすべて **バニラ互換フォーマット** です。Mod を外せばそのまま通常のワールドとして起動できます。キャッシュや管理データは `world/dcg/` にまとまっているため、不要ならそのフォルダを消すだけです。

### Q. 不正なクライアントが変な地形を送りつけてきませんか？
- サーバーはワーカーから返ってきた全チャンクを NBT 検証（セクション範囲・登録済みブロック/バイオーム/エンティティ種・期待ステータス）し、違反が 3 回起きるとそのワーカーを自動停止します。
- 2 人以上のワーカーがいる場合、一定確率（`verifyRate` / `crossCheckRate`）で同じタスクを別ワーカーに二重計算させてダイジェスト照合します。不一致が起きたタスクは注入されず破棄されます。
- すでにプレイヤーが近づいてサーバーが読み込んだチャンクや、ディスク上で変化したチャンクには絶対に上書きしません。

### Q. 既存のワールドに途中から導入できますか？
可能です。既存の探索済みエリアは最初 Blob が無い状態ですが、プレイヤーが近づくか、拠点周辺で `/dcg blob rebuild 24` のように実行すると遠景 Blob が生成されます。

### Q. 低スペック PC やノート PC のプレイヤーがワーカーを止めたい場合は？
- ノート PC がバッテリー駆動になったときは自動でワーカーを一時停止します。
- 手動で完全にオフにしたい場合は、クライアント側の `config/dcg-client.toml` で `worker.enabled = false` にします（遠景キャッシュ受信である機能 A はそのまま使えます）。
