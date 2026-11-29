# 高音質ステレオICレコーダー Android アプリ 詳細設計書 (v0.1)

対応する要求仕様は [SPEC.md](./SPEC.md) を参照。本書はその実装設計。

## 1. 全体アーキテクチャ

```
UI (Jetpack Compose)
  └─ ViewModel (AndroidViewModel)
        ├─ RecordingController ── bindService ──> RecordingService (Foreground Service)
        │                                              └─ StereoAudioRecorder (AudioRecordループ)
        │                                                    ├─ WavFileWriter
        │                                                    └─ AacFileWriter (MediaCodec+MediaMuxer)
        ├─ SettingsRepository (DataStore Preferences)
        ├─ RecordingRepository (JSON metadata index, app internal storage)
        └─ CertificateManager ── OkHttp ──> RFC3161 TSA
                       └─ TimestampClient (Bouncy Castle tsp)
```

- UI/ViewModel層は `AndroidViewModel` + `StateFlow` によるMVVM。
- 録音の実処理は **Foreground Service** に閉じ込め、画面回転・Activity破棄・画面オフに影響されず継続する。
- `RecordingController` はActivity/ViewModel側からServiceを bind し、`StateFlow<RecordingUiState>` を中継する薄いブリッジ。
- DIはHilt等を使わず、`Application`(`HqRecorderApp`)が保持する `AppContainer` による手動DIで簡素化。

## 2. パッケージ構成

```
com.hqrecorder.app
 ├─ HqRecorderApp.kt          Applicationクラス、AppContainer生成
 ├─ MainActivity.kt           権限リクエスト・NavHost起動
 ├─ core/AppContainer.kt      手動DIコンテナ
 ├─ audio/                    録音エンジン（Android依存だがUI非依存）
 ├─ service/                  Foreground Service・通知
 ├─ controller/                Service⇔UI ブリッジ
 ├─ storage/                  保存先(SAF)・録音メタデータ管理
 ├─ settings/                 ユーザー設定(DataStore)
 ├─ certificate/               RFC3161電子証明書
 └─ ui/                       Compose画面（theme/navigation/home/settings/list）
```

## 3. データモデル

### AudioQuality（audio/AudioQuality.kt）
録音フォーマット・音質を表す値オブジェクト。プリセット4種 + カスタム指定に対応。

| フィールド | 内容 |
|---|---|
| formatType | WAV / AAC |
| sampleRateHz | 44100 / 48000 / 96000 |
| bitDepth | WAVのみ有効。16 / 24 |
| aacBitrateBps | AACのみ有効 |

### RecordingMetadata（storage/RecordingMetadata.kt）
録音1件（分割ファイルはまとめて1件として扱う）のメタデータ。`recordings_index.json` にリストとして永続化（kotlinx.serialization、Roomは採用せず後述の理由で簡素化）。

```kotlin
data class RecordingMetadata(
  id: String, displayName: String,
  fileUri: String, folderUri: String,
  createdAtEpochMs: Long, durationMs: Long, fileSizeBytes: Long,
  formatType: String, sampleRateHz: Int, bitDepth: Int, aacBitrateBps: Int,
  certificateStatus: String,            // NONE / PENDING / ISSUED / FAILED
  certificateFileUri: String? = null,
  certificateIssuedAtEpochMs: Long? = null,
  certificateTsaUrl: String? = null,
  locked: Boolean = false,              // 削除保護(ロック)フラグ。SPEC.md 3.10 / 4.10節
  customLabel: String? = null,          // 論理ラベル(カスタム表示名)。SPEC.md 3.11 / 4.11節
  note: String? = null                  // メモ(アノテーション)。SPEC.md 3.11 / 4.11節
)
```

`customLabel`／`note` は名前付け・メモ（SPEC.md 3.11）の論理値。アプリ内インデックスにのみ保持し、実ファイル名・実ファイル属性・SAF権限は変更しない（`locked` と同じく再インストール／別端末／3.9再インポートでは引き継がれない）。ファイル名変更（SAFリネーム）は実ファイルに反映され、これらの状況でも保持される。
`locked` は削除保護(ロック)の論理フラグ（SPEC.md 3.10）。`readOnlyStatus`（実ファイル属性の読み取り専用化、9.6）とは独立した別概念で、ロックの付与・解除では実ファイル属性やSAF権限は変更しない。デフォルト `false`、新規録音・フォルダ走査でのインポート録音（3.9）はいずれも未ロック。

### AppSettings（settings/AppSettings.kt）
DataStore Preferencesに保存: 選択中の音質、保存先フォルダURI、電子証明書有効/無効、TSA URL、TSA認証ヘッダ、録音感度（ゲイン、`gainDb: Float`、デフォルト`0.0f`、格納可能範囲`-24.0f`〜`40.0f`。実際に適用される上限は録音開始時のソース選択に応じて`24.0f`/`40.0f`に制限される、4.9節参照）。TSA URLの初期値は`AppSettings.DEFAULT_TSA_URL`（FreeTSA.org、`https://freetsa.org/tsr`）とし、未設定のままでも電子証明書機能を有効化するだけで動作確認できるようにする（SPEC.md 3.5参照。設定画面から任意のTSAへ変更可能）。

## 4. 主要シーケンス

### 4.1 録音開始〜停止〜保存

1. `HomeScreen` の「録音開始」→ `HomeViewModel.startRecording()` → `RecordingController.startRecording(quality, folderUri)`
2. `ContextCompat.startForegroundService` でサービス起動、`bind()` 完了を `CompletableDeferred` で待ってから `RecordingService.startRecording()` を呼ぶ
3. `RecordingService` は `startForeground()` で通知表示 → `PARTIAL_WAKE_LOCK` 取得 → `StereoAudioRecorder.start()`
4. `StereoAudioRecorder` はアプリ内部領域の作業ディレクトリ (`filesDir/recording_work/<録音ID>/`) に一時ファイルとして書き込む（理由は5節。作業領域と保存の詳細は4.15節）
5. 停止時: バックグラウンド（`Dispatchers.IO`）で `StereoAudioRecorder.stop()` → 一時ファイル確定 → `RecordingSaver` が `SafStorageManager` 経由でユーザー指定フォルダへコピー（進捗を通知・ホーム画面に表示）→ `RecordingRepository.addRecording()` でメタデータ登録 → `RecordingPostProcessor` が端末署名・電子証明書（有効時）を非同期実行 → Foreground Service終了（4.15節）

### 4.2 音質切替
`SettingsScreen` でプリセット選択 → `SettingsRepository.updateQuality()` → DataStoreに保存 → 次回録音開始時に反映（録音中の動的切替は非対応、録音単位で固定という一般的なICレコーダーの挙動に合わせる）。

### 4.3 保存先指定 (SAF)
`ActivityResultContracts.OpenDocumentTree` でユーザーがフォルダ選択 → `SafStorageManager.persistPermission()` で永続化 → `SettingsRepository.updateSaveFolderUri()`。以後の録音はすべてこのフォルダへ保存。

### 4.4 電子証明書取得（オプション）
1. 録音確定後、設定で有効かつTSA URL設定済みなら `CertificateManager.issueCertificate(recording, tsaUrl, authHeader)` を実行
2. 内部でファイルをストリームで読みSHA-256ハッシュを算出（ファイル全体をメモリに載せない）
3. `TimestampClient`（Bouncy Castle `org.bouncycastle.tsp` API）でRFC3161 TSQを生成しTSAへPOST、TSRを検証
4. 取得した `TimeStampToken` を `<ファイル名>.tsr` として録音と同じSAFフォルダへ保存
5. 失敗時は `certificateStatus=FAILED` として記録し、録音一覧画面から手動再試行可能（自動リトライキュー/WorkManagerはMVPでは不採用、詳細は6節）

### 4.5 証明書検証
録音一覧で「検証」→ `CertificateVerifier.verify()` がファイルを再ハッシュ化し、`.tsr` 内の `messageImprintDigest` と比較。一致すれば発行時刻・TSA情報を表示、不一致なら改ざんの可能性を警告。

### 4.6 長時間録音時のファイル分割
WAVヘッダのサイズフィールドは32bitのため、1パートあたり約1.8GBに達したら `StereoAudioRecorder` が現在のパートを確定し `_part2`, `_part3`… として新規パートを開始。停止時にすべてのパートをまとめて1件の `RecordingMetadata`（`durationMs`/`fileSizeBytes` は合算）として保存する。

### 4.7 AudioFocus割り込み対応
1. `RecordingService.startRecording()` で `AudioManager.requestAudioFocus()`（`STREAM_MUSIC` / `AUDIOFOCUS_GAIN`）を取得し、`OnAudioFocusChangeListener` を登録する
2. フォーカス変化コールバックの `AudioManager` 定数（`AUDIOFOCUS_LOSS` / `AUDIOFOCUS_LOSS_TRANSIENT` / `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` / `AUDIOFOCUS_GAIN`）を、Android非依存の `audio/AudioFocusChangeType`（`LOST_PERMANENTLY` / `LOST_TRANSIENT` / `GAINED`）へ変換する
3. `audio/AudioFocusDecision.decide(changeType, policy, pausedByFocusLoss)` という純粋関数（ユニットテスト対象）が、ユーザー設定 `AudioFocusPolicy`（`PAUSE`/`CONTINUE`、デフォルト`PAUSE`）と現在の自動一時停止フラグから `PAUSE` / `RESUME` / `NONE` を判定する
4. `RecordingService` は判定結果に応じて `pauseRecording()` / `resumeRecording()` を呼び、`pausedByFocusLoss` フラグを更新する。ユーザーが通知/UIから手動で一時停止した場合はこのフラグを立てないため、フォーカス再獲得時に意図せず再開されることはない
5. `stopRecording()` / サービス破棄時に `abandonAudioFocus()` する
6. `AudioFocusPolicy` は `SettingsRepository` 経由でDataStoreに永続化し、設定画面から変更可能。録音中の変更も次回のフォーカス変化から反映される

### 4.8 録音の削除

1. `RecordingListScreen`の`RecordingRow`に削除アイコンボタンを追加。タップ時は`AlertDialog`で確認し、確定時のみ`RecordingListViewModel.deleteRecording(recording)`を呼ぶ
2. `deleteRecording()`は`Dispatchers.IO`上で`SafStorageManager.deleteRecordingFiles(context, recording)`を実行する。この関数は以下のURI・ファイルをDocumentFile経由(`DocumentFile.fromSingleUri(...).delete()`)で削除する
   - 音声本体（`fileUri`）
   - `certificateFileUri`（存在する場合のみ）
   - 将来実装される`startCertificateFileUri`/`signatureFileUri`/`publicKeyFileUri`（9.1/9.2実装後、`RecordingMetadata`にフィールドが追加された時点で対象に含める）
   - 区間ハッシュチェーン（`.chain.json`）: `RecordingMetadata`はこのURIを保持していないため、`folderUri`配下を`DocumentFile.findFile("<音声ファイルのdisplayName>.chain.json")`で検索してから削除する
3. 各ファイルの削除結果を集計し、存在したファイルすべての削除に成功した場合のみ`RecordingRepository.removeRecording(id)`でメタデータを除去し、`CustodyLogManager.append(CustodyAction.DELETED, id, now)`を記録する（9.4節、`CustodyAction`に`DELETED`を追加）
4. 1件でも削除に失敗した場合（例: SAFプロバイダ側のエラー、9.6の読み取り専用化が将来有効な場合の書き込み拒否）はメタデータを残したまま`RecordingListViewModel`の`deleteError: StateFlow<String?>`にエラーを設定し、一覧画面にSnackbar等で表示してユーザーが再試行できるようにする
5. 削除中は対象行にインジケータを表示し、多重タップによる二重実行を防ぐ

### 4.9 入力ソース選択と録音感度（ゲイン）調整（SPEC.md 3.1/3.8）

1. `StereoAudioRecorder.createAudioRecord(sampleRate, wantFloat, preferUnprocessed)`は`preferUnprocessed`（＝録音開始時点の`AppSettings.certificateEnabled`）に応じてソース探索順を切り替える。`true`（電子証明書ON、証拠性優先）なら`UNPROCESSED → CAMCORDER → MIC`、`false`（通常時）なら`CAMCORDER → MIC → UNPROCESSED`の順で`AudioRecord`初期化を試み、最初に成功したソースを採用する（対応ソースが端末依存のため、いずれの優先順でも他ソースへ自動フォールバックする）
2. `GainProcessor.maxGainDb(preferUnprocessed)`が、実際に選ばれたソースの傾向に応じたゲイン上限（CAMCORDER想定: `MAX_GAIN_DB`=+24dB、UNPROCESSED想定: `MAX_GAIN_DB_UNPROCESSED`=+40dB）を返す。`StereoAudioRecorder.start()`はこの上限を`maxGainDb`として保持し、以後の`setGainDb()`呼び出しをこの範囲にクランプする。上限は音質プリセット同様、録音開始時（＝ソース確定時）に固定される
3. `SettingsScreen`のスライダーは`settings.certificateEnabled`を見て`valueRange`を動的に切り替え（`GainProcessor.maxGainDb(preferUnprocessed = settings.certificateEnabled)`）、UI上でも録音時に適用される上限が視覚的にわかるようにする。スライダー操作 → `SettingsViewModel.setGainDb(db)` → `SettingsRepository.updateGainDb()` で`floatPreferencesKey`によりDataStoreへ即時永続化する（保存値自体は両モードの上限のうち広い方`MAX_GAIN_DB_UNPROCESSED`でクランプし、実際の適用上限は2.の録音開始時の判定に委ねる）
4. `RecordingController`（または`HomeViewModel`）は`SettingsRepository.settingsFlow`の`gainDb`変化を購読し、値が変わるたびに`StereoAudioRecorder.setGainDb(db)`（内部的に`@Volatile`なフィールドを更新）を呼び出す。録音中でも次の`readLoop()`反復から新しいゲイン値が即座に適用される（4.2の音質切替が録音開始時に固定されるのとは異なり、値自体はリアルタイム変更を許容する設計とした。理由は5節参照。ただし適用上限は2.の通り録音開始時点で固定）
5. `StereoAudioRecorder.readLoop()`は読み取ったバッファに対し、`writer`への書き込みおよびレベルメーター計算(`computeLevelShort`/`computeLevelFloat`)の前段で`GainProcessor.applyGainShort(buffer, frames, channelCount, gainDb)` / `applyGainFloat(...)`（`audio/GainProcessor.kt`、Android非依存の純粋関数としてユニットテスト対象）を適用する。この関数はdB→線形係数変換（`10^(db/20)`）、係数の乗算、表現範囲（16bit: ±32767、float: ±1.0）でのハードクリップ、L/Rチャンネル別のクリップ発生有無の判定を行い`GainProcessor.ChannelClipResult(leftClipped, rightClipped)`を返す（インターリーブされたバッファの偶数インデックスをL、奇数インデックスをRとみなす。4.12節参照）
6. クリップ有無・回数は`AudioLevel`に`leftClipped`/`rightClipped: Boolean`・`leftClipCount`/`rightClipCount: Int`フィールドを追加して`RecorderListener.onLevel()`経由でUIへ伝搬し、`LevelMeterRow`が警告表示（赤色化・回数表示）を行う。詳細は4.12節参照（SPEC.md 3.8/3.8.1参照）
7. `GainProcessor.autoReduceGainDb(currentGainDb, clipped, stepDb = AUTO_REDUCTION_STEP_DB)`（純粋関数、ユニットテスト対象）が、`clipped=true`の場合のみ`currentGainDb`から`stepDb`（デフォルト3dB）を引いた値を`MIN_GAIN_DB`でクランプして返す。`StereoAudioRecorder.readLoop()`は`autoGainReductionEnabled`（`@Volatile`、`setAutoGainReductionEnabled()`で設定）が有効かつ`applyGainShort/Float`の`ChannelClipResult.anyClipped`が`true`の場合にこの関数を呼び、戻り値が変化した場合のみ内部の`gainDb`を更新して`RecorderListener.onGainAutoReduced(newGainDb)`を通知する。連続する複数バッファでの過剰な追従を避けるため、直近の自動低減から`AUTO_REDUCTION_COOLDOWN_MS`（500ms）以内は再度の自動低減をスキップする（SPEC.md 3.8参照）
8. `RecordingService`（`RecorderListener`実装）は`onGainAutoReduced(newGainDb)`受信時に`SettingsRepository.updateGainDb(newGainDb)`を呼びDataStoreへ永続化する。これは4.の`settingsFlow`購読ループを経由して`SettingsScreen`のスライダー表示にも反映される（スライダー操作時と同じ経路をそのまま利用するため、UIとレコーダー間の状態は自動低減時も単一の真実源＝DataStoreに収束する）。自動低減の有効/無効自体も`AppSettings.autoGainReductionEnabled`として同じ`settingsFlow`購読ループで`StereoAudioRecorder.setAutoGainReductionEnabled()`に伝搬される。自動低減が実際に作動したことをユーザーに示す表示は4.12節参照

### 4.10 録音の削除保護（ロック）（SPEC.md 3.10）

1. `RecordingMetadata`に論理フラグ`locked: Boolean`（デフォルト`false`、3節）を追加する。ロックの実体はこのフラグのみで、実ファイル属性やSAF権限（9.6の読み取り専用化）は一切変更しない。全SAFプロバイダで一様に動作し、アンロックも確実に行える
2. ロックのドメインロジックはAndroid非依存の純粋オブジェクト`storage/RecordingLock`に分離（ユニットテスト対象）。`canDelete(recording)`はロック中なら`false`を返し、`apply(recordings, id, locked)`は対象IDのフラグを更新した新リストを返す（対象なし／変化なしなら等価なリストを返す）
3. `RecordingRepository.setLocked(id, locked)`は`RecordingLock.apply()`でリストを更新し、内容が変化した場合のみ`recordings_index.json`へ永続化する。付与・解除ともこの経路のみを使う
4. `RecordingListScreen`の`RecordingRow`に**常設のカギアイコン**（`Icons.Filled.Lock`／`LockOpen`）を配置し、アイコン自体がトグルを兼ねる（オーバーフローメニューには隠さない）。ロック中は施錠アイコン＋「削除保護: ロック中」ラベルで状態を明示する
5. ロック付与は確認なしで即時（`viewModel.setLocked(recording, true)`）。**アンロックは確認ダイアログ**を挟んでから`setLocked(recording, false)`を呼ぶ（誤操作による保護解除→誤削除を防止）
6. ロック中の削除は、削除確認ダイアログの前段でブロックする。`onDelete`はロック中なら削除ダイアログを開かず「ロック中のため削除できません」旨の案内ダイアログを表示しアンロックへ誘導する。加えて`RecordingListViewModel.deleteRecording()`でも`RecordingLock.canDelete()`で二重にガードし、UIを迂回しても削除されないようにする
7. 本機能は誤削除防止が目的であり、3.6のChain of Custody（非改ざん・真正性証明）とは目的が異なるため、ロック／アンロック操作は`CustodyLogManager`へ記録しない（`deleteRecording`成功時の`DELETED`記録は4.8のまま維持）
8. 保持先の制約（SPEC.md 3.10）: ロック状態はアプリ内インデックスにのみ存在するため、アプリ再インストール／データ消去や、クラウド同期フォルダを共有する別端末では引き継がれない。3.9のフォルダ走査でインポートされた録音も未ロック扱い（`RecordingFolderScanner`は`locked`を指定せずデフォルト`false`のまま生成）

### 4.11 録音の名前付け・メモ（アノテーション）（SPEC.md 3.11）

名前付けは「ファイル名変更（SAFリネーム）」と「論理ラベル（`customLabel`）」を併用し、メモは論理値（`note`）として持つ。

1. `RecordingMetadata`に論理値`customLabel: String?`／`note: String?`（デフォルト`null`、3節）を追加。論理ラベル・メモはアプリ内インデックスの値のみで、実ファイル名・実ファイル属性・SAF権限は変更しない
2. Android非依存の純粋ロジックを分離しユニットテスト対象とする:
   - `storage/RecordingAnnotation`: `hasCertificateArtifacts(recording)`（証明書／証拠性サイドカーの有無をインデックス上のフィールドで判定）、`canRename(recording)`（証明書付きは`false`）、`normalizeText(input)`（前後空白除去・空文字→null）、`applyAnnotation(recordings, id, customLabel, note)`（対象IDのみ更新、対象なし／不変時は等価リスト＝`RecordingLock.apply`と同方針）
   - `audio/RecordingFileNaming`にリネーム用の命名関数を追加: `stablePrefix`（タイムスタンプ＋品質タグの抽出）、`sanitizeLabelForFileName`（使用不可文字除去・空白→`_`）、`renamedBaseName`（安定部分を維持しユーザー名を付加、空なら自動生成名へ復帰、命名規則不一致は`null`）、`userLabelFromBaseName`（編集UI初期値用）
3. SAFリネーム本体は`SafStorageManager.renameRecordingFiles(context, recording, userLabel)`。命名規則（タイムスタンプ＋品質タグ＋拡張子）を維持し、分割パート（`_partN`、3.4）を同一ベース名へ一括改名。結果は`RenameResult`（`Success`/`NoChange`/`InvalidName`/`Collision`/`Unsupported`/`Failed`）で返す。同名衝突（改名対象自身を除く既存ファイル）は`Collision`で拒否。part1を先に改名して新URIを取得する
4. `RecordingRepository.setAnnotation(id, customLabel, note)`で論理値を更新（`RecordingAnnotation.applyAnnotation`経由、不変時は永続化を省略）。SAFリネーム成功時は`updateRecording`で`displayName`＝新ベース名・`fileUri`＝新URIへ更新し、`customLabel`はクリア（名前が実ファイル名に反映されたため）
5. `RecordingListViewModel.saveAnnotation(recording, name, note, useFileRename)`: `useFileRename`かつ`canRename`ならSAFリネームを試み、`Unsupported`/`InvalidName`時は論理ラベルへフォールバック（`annotationMessage`で通知）、`Collision`はメモのみ保存しエラー通知、`Failed`はメモのみ保存し再同期を促す。証明書付き録音・論理ラベル選択時は`customLabel`／`note`のみ更新
6. `RecordingListScreen`の`RecordingRow`に鉛筆アイコン（`Icons.Filled.Edit`）を常設。編集ダイアログ（`AnnotationEditDialog`）で名前・メモ・「実ファイル名を変更する」トグルを提供。証明書付き録音ではトグルを出さず論理ラベルのみに限定する旨を明示。一覧では自動生成名（`displayName`）の下に`customLabel`／`note`をサブラベルとして併記
7. 「録音中はリネーム不可」（SPEC.md 3.11）は、録音中の当該録音は停止・保存（`finalizeRecording`）まで`RecordingRepository`へ登録されず一覧に現れないため、構造的に満たされる（一覧からしか編集導線が無い）
8. 保持先の制約（SPEC.md 3.11）: `customLabel`／`note`はロック状態（4.10）と同じくアプリ内インデックスのみ。SAFリネームは実ファイルに反映されるため、別端末・3.9再インポート後も保持される

### 4.12 クリッピングの視覚化（SPEC.md 3.8.1、issue #32）

1. `audio/ClippingTracker`（Android非依存の純粋クラス、ユニットテスト対象）がクリッピングの発生時刻と累積回数を保持する。`onClip(nowMs)`で記録、`isActive(nowMs)`は直近`holdMs`（デフォルト1000ms）以内の発生有無を返す（レベルメーターの赤色化に使用）、`count`は累積発生回数（回数表示に使用）、`reset()`で両方をクリアする
2. `StereoAudioRecorder`はL/R用に`ClippingTracker`を1つずつ保持し、`start()`（新規録音開始）のたびに`reset()`する（一時停止・再開をまたいでは`reset()`しないため、同一録音内では積算を継続する。SPEC.md 3.8.1参照）
3. `readLoop()`は`applyGainShort/Float`が返す`ChannelClipResult`の`leftClipped`/`rightClipped`に応じて対応する`ClippingTracker.onClip(now)`を呼び、`onLevel()`エミット時（約100ms間隔）に両トラッカーの`isActive(now)`/`count`を`AudioLevel`へ格納する。赤色化の継続判定は真の壁時計時間ベースで行うため、クリップが発生しなくなれば次の`onLevel`エミットまでに自然に`false`へ戻る
4. `LevelMeterRow`は`leftClipped`/`rightClipped`をそのままバーの色（`MaterialTheme.colorScheme.error`）に反映し、`leftClipCount`/`rightClipCount`をL/Rラベル横に数値表示する。Composable自体は保持・タイマー管理を行わず、渡された状態をそのまま描画するだけの薄い層とする
5. クリッピング時自動ゲイン低減（4.9節）が実際に作動したことは、`RecordingUiState.autoGainReductionDb: Float?`（`RecordingService.onGainAutoReduced()`で設定）で表現する。`SettingsViewModel.autoGainReductionNotice`（`RecordingController.uiState`由来）を`SettingsScreen`のゲインスライダー直下でラベル表示する。次に自動低減が発生すると値が更新され、ユーザーが`SettingsViewModel.setGainDb()`でスライダーを手動操作すると`RecordingController.clearAutoGainReductionNotice()` → `RecordingService.clearAutoGainReductionNotice()`経由で`null`に戻り、ラベルが消える（時間経過による自動消去は行わない）

### 4.13 録音前の音量確認モニタリング機能（SPEC.md 3.12、issue #31）

1. `RecordingState`に`MONITORING`を追加。`StereoAudioRecorder.start()`は`workDir`を`File?`（nullable）に変更し、`workDir == null`のときは`monitorOnly = true`として`AudioFileWriter`（`writer`）を生成せず、区間ハッシュチェーン用の`chainThread`も起動しない。`readLoop()`のマイク入力取得・`GainProcessor`によるゲイン適用・`ClippingTracker`によるクリッピング検出（4.12節）・`onLevel()`エミットは通常録音と共通のコードパスをそのまま通り、`writer`が`null`であるぶんファイル書き込み系の呼び出し（`writer?.writeShortFrame`等の安全呼び出し）のみが自然に無効化される
2. **シームレスな録音移行**: `start()`のファイル出力初期化部分を`beginFileOutput()`（`writer`生成・`openNewPart()`・`chainThread`起動）へ切り出し、モニタリング用の新規公開メソッド`beginRecordingFromMonitoring(workDir, baseFileName)`から呼び出せるようにした。これにより`AudioRecord`・`readThread`は再起動せず、同一セッションのまま録音へ移行できる（音切れなし）。`leftClipTracker`/`rightClipTracker`・`gainDb`は`start()`時のみ`reset()`／再設定されるため、`beginRecordingFromMonitoring()`経由の移行では引き継がれる（リセットされない）
3. `beginFileOutput()`はモニタリングを開始した`RecordingService`側の呼び出しスレッド（`serviceScope`、`readThread`とは別スレッド）から呼ばれ得るため、`writer`・`chainRecorder`フィールドを`@Volatile`にしてスレッド間の可視性を保証している（`currentPartFilePath`は元から`@Volatile`）。`openNewPart()`内で`writer`→`chainRecorder`→`currentPartFilePath`の順に代入することで、`readLoop()`/`chainCheckpointLoop()`側が更新後の`currentPartFilePath`を観測した時点で先行する`writer`/`chainRecorder`の書き込みも安全に可視化される（Safe Publicationパターン）
4. `RecordingService.startMonitoring()`は`startForeground()`・`acquireWakeLock()`を呼ばない（Foreground Service化しない、SPEC.md 3.12）。`startRecording()`は現在の状態が`MONITORING`なら`beginRecordingFromMonitoring()`（新規メソッド）へ分岐し、そうでなければ従来どおり新規`StereoAudioRecorder`を生成する。移行時のファイル名の品質タグは、渡された`quality`引数ではなく`StereoAudioRecorder.activeQuality`（モニタリング開始時に確定した値）を使い、`AudioRecord`のサンプルレート等との不整合を防ぐ
5. **画面非表示での自動停止**: Foreground Service化しないため、ホーム画面がフォアグラウンドで可視である間のみ動作する前提とする。`HomeScreen`は`LocalLifecycleOwner`の`Lifecycle.Event.ON_STOP`（アプリのバックグラウンド化・画面消灯）と、Composableの`onDispose`（他画面への遷移によりHome画面がコンポジションから外れる場合。`HomeViewModel`自体はNav Composeのバックスタックに残るため`onCleared()`では検知できない）の両方で`HomeViewModel.stopMonitoring()`を呼ぶ。`RecordingService.stopMonitoring()`は現在の状態が`MONITORING`でなければ何もしないため、録音中（Foreground Service動作中）に誤って停止させることはない
6. モニタリング中のゲインスライダーは`HomeScreen`内に`GainSliderSection`として実装し、`SettingsScreen`のスライダーと同じ`AppSettings.gainDb`（`HomeViewModel.setGainDb()` → `SettingsRepository.updateGainDb()`）を操作する。両画面はどちらも`SettingsRepository.settingsFlow`を購読するため、一方の操作がもう一方にも即座に反映される

### 4.14 「今鳴った」マーカー（SPEC.md 3.13、issue #41）

1. **位置の算出**: `StereoAudioRecorder`は現在のpartへ書き込んだフレーム数（`partFramesWritten`、`openNewPart()`で0にリセット）を`readLoop()`内で加算する。`addMarker()`は`partFramesWritten / sampleRate`を秒として採用する。一時停止中は`readLoop()`が読み取り・書き込みを行わないため、一時停止時間は自然に含まれず、録音ファイル内の位置と一致する。AACもエンコーダへ渡したPCMフレーム数で数えるため、WAVと同じ基準になる
2. **スレッド安全性**: `addMarker()`（UI・通知アクションのスレッド）と、`readLoop()`内のフレーム加算・part切り替え（`maybeRotate()`）・part終了が競合しないよう、これらを同一ロック（`markerLock`）で保護する。これにより、マーカーは必ず「その時点で書き込み中のpart」のファイルへ記録される
3. **保存形式**: 書式は純粋関数`MarkerLabelFormat`（`audio/MarkerLabelFormat.kt`）に切り出し、単体テストで検証する。1行 = `<秒(小数6桁)>\t<秒(小数6桁)>\tmarker<連番> HH:mm:ss\r\n`、UTF-8（BOMなし）。連番は`StereoAudioRecorder`が録音単位（全part通し）で管理する
4. **書き込みの流れ**: 作業ディレクトリ（`filesDir/recording_work/<録音ID>/`、4.15節）上の`<partファイルのベース名>_markers.txt`へ、押すたびに`FileOutputStream(append = true)`で1行追記して閉じる（flush）。マーカーが無いpartではファイルを作らない。part終了時は`AudioFileWriterResult.markerSidecarPath`に記録する。保存先へのコピーは`RecordingSaver.save()`（4.15節）が担い、各partの音声を保存できたときに、同じ作業ディレクトリ上の`<partファイルのベース名>_markers.txt`があれば`.chain.json`と同様に保存先フォルダへコピー（MIME `text/plain`）して作業ファイルを削除する。押すたびにflushしているため、強制終了後の回収でもファイルの実在から判定して保存される。マーカーのコピーに失敗しても音声の保存は成功扱いとし、「マーカーの保存に失敗しました」をエラー表示する
5. **UI・通知**: `RecordingUiState.markerCount`でホーム画面と通知に件数を表示する。ホーム画面はRECORDING中のみ「マーカー」ボタンを表示し、通知はRECORDING中のみ`ACTION_MARKER`アクションを追加する（一時停止中・モニタリング中は表示しない）。記録できたら`Vibrator`で短く（50ms）振動させる（`VIBRATE`権限を追加）
6. **サイドカーとしての扱い**: `SafStorageManager.deleteRecordingFiles()`は、削除する音声ファイル名のベース名に`_markers.txt`を付けたファイルを同じフォルダで探し、あれば削除する（`.chain.json`と同じ扱い）。`renameRecordingFiles()`は、改名する各part（`oldBase(_partN)?`）に対応する`_markers.txt`も同じ接尾辞で`newBase`へ改名し、同名衝突の確認対象にも含める。`RecordingFolderScanner`は`.wav`/`.m4a`だけを取り込むため、`_markers.txt`は取り込まれない

### 4.15 録音データの保存の確実性（SPEC.md 3.4.1、issue #44 / #40）

1. **作業ディレクトリ**: `storage/RecordingWorkspace` が録音ごとの作業ディレクトリ `filesDir/recording_work/<録音ID>/` を管理する。録音開始時（`StereoAudioRecorder.start()`/`beginRecordingFromMonitoring()`の前）に作成し、同ディレクトリへ録音情報 `session.json`（`PendingRecordingManifest`）を書く。part・`.chain.json`等の作業ファイルもすべてこのディレクトリに置く
2. **`PendingRecordingManifest`**（kotlinx.serialization、`storage/PendingRecordingManifest.kt`）: `recordingId`、`baseName`、`folderUri`、品質（`formatType`/`sampleRateHz`/`bitDepth`/`aacBitrateBps`）、`createdAtEpochMs`、開始時刻証明（`startCertificateFileUri`/`startCertificateIssuedAtEpochMs`、発行完了時に追記）、`parts`（partファイル名ごとの `PendingPart`: `finalized`、`durationMs`、`sizeBytes`、`chainFileName`、`savedUri`、`copyingUri`）。更新は同ディレクトリの一時ファイルへ書いてから`renameTo`で置き換える（書き込み途中で強制終了しても壊れた`session.json`を残さない）。part確定時（`RecorderListener.onPartFinished`）に`finalized=true`・長さ・サイズを記録する
3. **WAVヘッダの先行書き込み**: `WavFileWriter.start()` は44バイトのゼロ埋めではなく、サイズフィールドを0とした正しいヘッダ（fmtチャンクを含む）を先に書く。ヘッダの組み立て・修復は純粋ロジック `audio/WavHeader` に切り出す。強制終了後の修復時は、ファイル先頭のfmtチャンクからチャンネル数・bit深度を読み、`dataSize = (ファイル長 - 44)` をフレーム長（`blockAlign`）の倍数へ切り捨て、RIFF/dataのサイズフィールドを書き直す（端数はファイルごと切り詰める）
4. **保存処理（`storage/RecordingSaver`）**: 作業ディレクトリのpartを番号順に保存先へコピーする。partごとに
   - 保存先にファイルを作成したら、コピー前にそのURIを`copyingUri`として`session.json`へ記録する
   - `SafStorageManager.copyLocalFileIntoUri()` は進捗コールバック付きでコピーする（コピー済みバイト数を通知）
   - 成功したら`savedUri`を記録して`copyingUri`を消し、作業ファイル（part本体・`.chain.json`）を削除する。読み取り専用化（9.6）もここで行う
   - 失敗したら保存先に作成したファイルを`DocumentsContract.deleteDocument`で削除し、作業ファイルは残す。次のpartの保存は続行する
   - 全partの保存に成功したら作業ディレクトリごと削除する。1partでも失敗した場合は作業ディレクトリを残す（`session.json`の`savedUri`で保存済みpartを判別し、次回は未保存partだけを保存する）
5. **メタデータ登録**: 1partでも保存できたら、`recordingId`を`id`とする`RecordingMetadata`を登録する（`fileUri`は最初に保存したpart、長さ・サイズは保存済みpartの合計）。既に同じ`id`が登録済み（前回の部分保存）の場合は`updateRecording`で合計値を更新する。新規登録時のみ`CustodyAction.CREATED`を記録し、`RecordingPostProcessor`（端末署名・TSA。従来の`RecordingService.finalizeRecording()`後半を切り出したもの）を実行する
6. **停止処理のバックグラウンド化**: `RecordingService.stopRecording()` は状態を`STOPPING`にしてすぐ戻り、`serviceScope`の`Dispatchers.IO`上で `recorder.stop()` → `RecordingSaver` → メタデータ登録を行う。完了後にメインスレッドで`IDLE`へ戻し、`PARTIAL_WAKE_LOCK`解放・`stopForeground`・`stopSelf`する。進捗は`RecordingUiState.saveProgressPercent`（0〜100）で公開し、通知（タイトル「保存中…」、本文に%、操作ボタンなし）を1%刻みで更新する。`STOPPING`中は`startRecording()`/`startMonitoring()`を受け付けない（既存の`IDLE`判定）
7. **`StereoAudioRecorder.stop()`の終了待ち**: `running=false`の後、読み取りスレッドの終了を待つ。2秒待っても終わらない場合は`AudioRecord.stop()`でブロッキング読み取りを解除してから、スレッドが終わるまで待つ。書き込み中のファイルを先に閉じることはしない
8. **未保存の録音の回収（`storage/PendingRecordingRecovery`）**: `filesDir/recording_work/`配下で`session.json`を持つディレクトリを列挙し、`ActiveRecordingSessions`（プロセス内の録音中・保存中の録音IDの集合。`RecordingService`が録音開始時に追加し、保存処理の終了時に除く）に含まれないものを対象にする。ディレクトリ内のpartファイルを列挙して種類を判定する純粋ロジック `PendingRecoveryPlanner` は、partごとに「確定済み」「WAV修復が必要（`finalized=false`のWAV）」「未確定AAC（そのまま保存）」「保存済み（`savedUri`あり、ファイル無し）」を判定する。`copyingUri`が残っているpartは、先にそのURIのドキュメントを削除してから保存し直す。その後4〜5と同じ処理を行う。`session.json`の無いディレクトリは対象外とし、削除もしない
   - 呼び出し: `HqRecorderApp.onCreate()`のバックグラウンド処理と、`RecordingListViewModel.syncWithFolders()`の先頭（フォルダ走査の前。保存したpartがインポート扱いで二重登録されないようにするため）。同時実行しないよう`Mutex`で直列化する
   - 結果（保存できた録音数・保存できなかった録音数・残っている未保存の録音数）を返し、一覧画面に表示する
9. **既存の`cacheDir/recording_tmp/`**: 旧バージョンの作業ファイルには`session.json`が無いため回収対象外とする（触らない。キャッシュとしてOSに削除される）

## 5. 設計判断・簡略化した点（MVPでの割り切り）

| 項目 | 採用した設計 | 理由 |
|---|---|---|
| 録音時の書き込み先 | 一時的にアプリ内部領域（`filesDir/recording_work/`）へ書き込み、停止後にSAF宛先へコピー | SAFのUriは提供元（特にクラウド系DocumentsProvider）によってはシーク不可なストリームしか得られず、WAVヘッダの後書き（サイズ確定）ができない。ローカルの`RandomAccessFile`で確定してからコピーする方式にして信頼性を優先した。当初は`cacheDir`を使っていたが、ストレージ逼迫時にOSが長時間録音中のファイルを削除し得るため、`filesDir`へ変更した（issue #44）。停止時に録音サイズ分の空き容量が追加で必要になる点は許容する。 |
| 録音履歴の永続化 | Room DBではなくJSONファイル（kotlinx.serialization） | 件数が数千件規模になりにくいICレコーダー用途では過剰。KSP/アノテーション処理の依存を減らしビルドの堅牢性を優先。 |
| 証明書の自動リトライ | WorkManagerではなく、一覧画面からの手動再試行 | 初期リリースではネットワーク制約付きバックグラウンドジョブの複雑さを避けた。将来WorkManagerへの置き換えは容易な構造にしている。 |
| 通話等によるマイク割り込み処理 | `AudioManager`のAudioFocusコールバックのみで検知（4.7節） | AudioFocus APIは本来再生用だが、通話アプリ等は着信/通話開始時に`AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`相当でフォーカスを要求するため、間接的な割り込み検知の手段として利用する。`PhoneStateListener`/`READ_PHONE_STATE`によるより厳密な通話状態検知や、Bluetooth接続変化の個別ブロードキャスト受信は権限スコープ拡大・実装コストの観点からスコープ外とし、将来の拡張ポイントとする。 |
| 24bit WAV | `AudioRecord`の`ENCODING_PCM_FLOAT`で取得しアプリ側で24bit整数へ変換。非対応機種は16bit/モノラルへ自動フォールバック | Android標準APIには24bit整数の直接指定がないため。 |
| 録音削除時の部分失敗 | 音声本体・サイドカーの一部でも削除に失敗したらメタデータは削除せず全体を失敗扱いにする（部分成功を許容しない） | メタデータだけ消えて実ファイルがSAF上に孤立して残る状態（"孤児ファイル"）を避け、ユーザーが一覧から再試行できるようにするため。 |
| ゲイン設定の反映タイミング | 音質プリセット（4.2、録音開始時に固定）とは異なり、録音中でも設定変更を即座に反映する | `AudioRecord`の再初期化を伴わないソフトウェア的な係数適用のため実装コストが低く、録音しながら感度を微調整したいICレコーダーとしての利用シーンを優先した。 |
| クリッピング検知の粒度 | L/Rチャンネル別に、1秒間の赤色化保持（`ClippingTracker.isActive`）と録音単位の累積回数（`ClippingTracker.count`）のみを保持し、ピーク値やサンプル単位の詳細な統計・ログまでは保持しない（issue #32で回数表示を追加、4.12節） | 当初（issue #26）はバッファ単位の簡易フラグのみで十分と判断したが、ユーザーからクリッピングの発生頻度を把握したいという要望（issue #32）を受け、実装・検証コストの低い「回数カウント＋一定時間の赤色化保持」までは拡張し、サンプル単位のピーク値等の詳細統計は引き続きユースケースに対して過剰と判断した。 |
| 入力ソース優先順位の切替トリガー | 独立した「生音優先/動画マイク優先」トグルを新設せず、既存の`AppSettings.certificateEnabled`（電子証明書付与ON/OFF）をそのままソース選択のトリガーに流用する | 電子証明書は証拠性を重視するユーザーが有効化する設定であり、「証拠性のためAGC非適用の生音が欲しい」というニーズと一致する。新規トグルによるUIの複雑化・設定間の不整合（証明書はONだがCAMCORDER優先、等）を避けた。 |
| クリッピング時の自動ゲイン低減の追従方式 | クリップ検出のたびに固定ステップ(3dB)で下げるシンプルな比例なしの制御とし、500msのクールダウンのみで過剰追従を防ぐ。ゲインを自動で上げ直す機構は持たない | 本格的なAGC（ピーク検出の平滑化、リリースタイムを持つ復帰制御等）は実装・検証コストが高く、MVPでは「音割れの致命的な悪化を防ぐ」という目的に対して過剰と判断した。上げ直しを自動化しないのは、無音区間明けの急な大声等で意図せずゲインが上がり再度クリップする振動を避けるため。ユーザーが手動で上げ直す操作は引き続き可能（SPEC.md 3.8参照）。 |
| 音量確認モニタリングのバックグラウンド継続（issue #31） | Foreground Service化・WakeLock取得を行わず、ホーム画面がフォアグラウンド表示中のみ動作させる（画面非表示で自動停止、4.13節） | 録音ファイルを生成しない一時的な事前チェック用途であり、本番録音（3.4）のような画面オフ長時間動作の要件はない。常時通知やWakeLockを避けることで実装・UI双方をシンプルに保てる。バックグラウンド継続が必要な用途が今後出てきた場合の拡張ポイントとして`beginFileOutput()`/`beginRecordingFromMonitoring()`の分離構造を用意してある。 |
| 「今鳴った」マーカーの保存先（issue #41） | 録音本体と同じく作業領域へ追記し、停止時に保存先へコピーする（保存先へ直接追記しない、4.14節） | SAFのプロバイダによっては追記モードで開けないものがあるため。録音本体も作業領域にあり、異常終了時は本体も失われるので、マーカーだけを先に保存先へ書いても実用上の意味が小さい。 |

## 6. 権限とマニフェスト

- `RECORD_AUDIO` / `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MICROPHONE`(API29+で宣言、API34+で実効的に必須) / `POST_NOTIFICATIONS`(API33+) / `WAKE_LOCK` / `INTERNET`（証明書オプション時のみ通信）
- `RecordingService` は `android:foregroundServiceType="microphone"` を宣言

## 7. 使用ライブラリ

| ライブラリ | 用途 |
|---|---|
| Jetpack Compose (BOM 2024.06) + Material3 | UI |
| Navigation Compose | 画面遷移 |
| AndroidX DataStore Preferences | 設定永続化 |
| kotlinx.serialization (JSON) | 録音メタデータ永続化 |
| kotlinx.coroutines | 非同期処理 |
| AndroidX DocumentFile | SAF操作 |
| OkHttp | TSA通信 |
| Bouncy Castle (`bcpkix-jdk18on`) | RFC3161 TSQ/TSR (ASN.1) 生成・解析 |

## 8. 今後の拡張ポイント

- WorkManagerによる証明書取得の自動バックグラウンドリトライ
- `PhoneStateListener`/`READ_PHONE_STATE`による通話状態の直接検知、Bluetooth接続変化（`ACTION_ACL_CONNECTED`等）の個別ブロードキャスト受信によるAudioFocus割り込み検知の精度向上（現状はAudioFocusコールバックのみ、4.7節）
- ノイズリダクション/AGCの明示トグル（現状は電子証明書ON/OFFに連動したCAMCORDER/UNPROCESSED自動切替のみ、4.9節）
- タブレット/外付けマイク（USB-Audio）対応
- 証拠性強化機能（SPEC.md 3.6）→ 詳細は9節
- 読み取り専用化（9.6、issue #10）実装後、削除操作が書き込み拒否で失敗するケースの扱い見直し（読み取り専用解除の可否確認、不可時のユーザー案内文言の整備）

## 9. Phase 3設計方針: 証拠性強化機能（SPEC.md 3.6対応）

証拠性強化機能は7項目のうち9.1〜9.4を実装済み、残り（9.5〜9.7）は設計方針の整理に留め実装は今後のissueで行う。既存の`certificate/`パッケージを拡張する形とし、新規パッケージは設けない想定（`certificate/custody/`, `certificate/signing/` のサブパッケージ程度に留める。9.3は`certificate/chain/`）。

### 9.1 開始時刻証明（実装済み）
録音開始時（`RecordingService.startRecording()`直後）に乱数シード（`SecureRandom`生成のnonce）を生成し、そのハッシュを3.5と同じ`TimestampClient`経由でTSAへ送信・トークン化。`RecordingMetadata`に`startCertificateFileUri`として保持し、終了時証明（既存の`certificateFileUri`）とペアで「開始時刻〜終了時刻の間に生成された」ことを示す。TSAへの送信は録音開始と同時に非同期で開始し、録音停止時の`finalizeRecording()`で結果を待ち合わせて`RecordingMetadata`へ反映する（証明書機能が無効、またはTSA通信失敗時は`startCertificateFileUri=null`のまま終了時刻証明のみで運用）。開始/終了の順序整合性判定は`certificate/StartEndTimeValidator`に純粋関数として分離しユニットテスト対象とし、`CertificateVerifier.verifyStartEndOrder()`が実際のTSRペアからTSA発行時刻を取り出して用いる。一覧画面の「検証」操作時に自動で突き合わせる。

### 9.2 端末鍵による電子署名（実装済み）
`android.security.keystore.KeyGenParameterSpec`でECDSA鍵ペアをAndroid Keystoreに生成（`setIsStrongBoxBacked(true)`を端末対応時は優先指定、非対応時は`StrongBoxUnavailableException`をキャッチしてTEEへフォールバック。`certificate/signing/DeviceKeyManager`）。鍵はKeystore外へエクスポート不可（`setUserAuthenticationRequired`は録音の自動化を妨げるため要件からは外す）。証明書機能ON（既存の`certificateEnabled`設定を流用）かつ録音確定時、`RecordingService.finalizeRecording()`でファイルハッシュに対し`Signature`APIで署名し、`<ファイル名>.sig`として保存（`certificate/signing/DeviceSigningManager`）。署名検証用の公開鍵は`<ファイル名>.pub`（X.509エンコード）として同時にエクスポートし、第三者が端末にアクセスできなくても検証できるようにする。検証ロジック自体は標準JCA APIのみに依存する`certificate/signing/DeviceSignatureVerifier`に純粋関数として分離し（AndroidKeystore非依存のためユニットテスト対象）、一覧画面の「検証」操作時にも自動で突き合わせる。鍵生成・署名自体はAndroid Keystore依存が強くInstrumentedテスト中心。

### 9.3 区間ハッシュチェーン（実装済み）
`StereoAudioRecorder`が音声読み取りスレッドとは別の専用スレッド（`StereoAudioRecorder-Chain`、優先度`MIN_PRIORITY`）で1秒間隔にポーリングし、一定間隔（デフォルト30秒、`chainIntervalMs`で変更可）ごとに前回チェックポイント以降の新規区間だけをファイルから読み直してSHA-256を算出する（`audio/IntervalHashChainRecorder`）。各区間ハッシュは「前区間のハッシュ＋今区間の内容ハッシュ」を連結して再ハッシュする方式（簡易Merkle chain、`certificate/chain/IntervalHashChainBuilder`、純粋ロジックとしてユニットテスト対象）とし、パート確定時に`<ファイル名>.chain.json`へ区間ごとの `{ index, offsetBytes, hash }` のリストとして保存、SAF保存先フォルダへ音声ファイルとあわせてコピーされる。これにより録音全体を送らずとも特定区間のみの差し替えを検知可能。

WAVはヘッダのサイズフィールドを`stop()`時に書き戻すため、ヘッダ領域を区間ハッシュの対象に含めると「ヘッダ確定」自体が誤検知の原因になる。これを避けるため、`openNewPart()`で`writer.start()`直後（まだ音声データを書き込む前）のオフセットを起点とし、ヘッダ領域はチェーンの対象外とする。

### 9.4 Chain of Custodyログ（実装済み）
録音メタデータとは別に`custody_log.jsonl`（追記専用JSON Lines、app内部ストレージ）を導入（`certificate/custody/CustodyLogManager`）。各エントリは `{ timestampEpochMs, action, actor, targetRecordingId, prevEntryHash, entryHash }` を持ち、`entryHash`は自分以外の全フィールド+`prevEntryHash`のSHA-256とすることで改ざん時に連鎖が破綻し検知できるようにする（連結・検証ロジックは`certificate/custody/CustodyLogChain`として純粋関数に分離しユニットテスト対象）。`action`は `CREATED / COPIED / SHARED / VERIFIED / EXPORTED / DELETED` の6種を定義し、現状は録音確定時（`RecordingService.finalizeRecording()`）に`CREATED`、証明書検証時（`RecordingListViewModel.verify()`）に`VERIFIED`、個別削除成功時（`RecordingListViewModel.deleteRecording()`、4.8節）に`DELETED`を記録する。`COPIED/SHARED/EXPORTED`は共有・エクスポート機能実装時に追加する。`actor`は現状は端末のInstallation ID相当（Firebase等は使わず自前でUUID生成しSharedPreferencesに保持）のみで、マルチユーザー識別は将来検討。

### 9.5 TSA発行者証明書チェーンの検証
`CertificateVerifier.verify()`を拡張し、`TimeStampToken.getTimeStampInfo()`の照合に加えて、`SignerInformationVerifier`（Bouncy Castle）でTSA署名証明書の署名検証・有効期限・失効情報（CRL/OCSP、対応TSAが提供する場合）を確認する。信頼するルートCA証明書はアプリ内にプリセット同梱＋設定画面でユーザー追加可能とする。

### 9.6 保存後の読み取り専用化
SAF経由の`DocumentFile`は直接パーミッションビットを持たないため、`DocumentsContract`がサポートするプロバイダでは書き込みFlagを落とす操作を試み、非対応プロバイダ（多くのクラウドDocumentsProvider含む）では「読み取り専用化不可」の旨をUIに明示するに留める。WORM対応が必要な場合は、外部の証跡管理システムへのエクスポート運用をユーザーに委ねる（アプリ側での完全な保証は困難なため過度な約束はしない）。

### 9.7 時刻源の信頼性表示
`SntpClient`（AndroidX等の軽量実装、または自前実装）で録音開始時に主要NTPサーバとシステム時刻の差分を確認し、閾値（例: ±2秒）を超える場合は`RecordingMetadata`に`clockReliability = UNVERIFIED`等のフラグを記録。ネットワーク不通時はチェックをスキップし`clockReliability = UNKNOWN`とする。録音一覧・証明書詳細画面でこのフラグを表示し、時刻証明の信頼性判断材料とする。
