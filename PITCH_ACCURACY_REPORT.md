# Pitchline Android ピッチ解析検証報告

## 現行コードの調査

| 処理 | 改修前 `69364edff3e9af51a3d1525721c43d9999ec526d` |
| --- | --- |
| 音声と時刻 | `AudioImport` がソースのサンプリングレートを保って内部 float PCM に変換。編集側はソースレートの12 msを整数サンプルに丸めて使用 |
| YIN | `dsp.cpp` の従来版はデシメーション後に約24 msの累積平均正規化差分を計算し、エネルギー閾値、有声候補、倍周期を評価。高速・従来既定のViterbi版は24–32 msの窓、最大8候補、ステレオの位相相殺時の片チャネル選択を実装済み |
| RMVPE | 解析タブで手動選択する追加エンジン。16 kHzモノラル、2秒コアと前後約480 ms、360ビンの最大値から局所重み付き平均。10 msの出力を編集側の12 msへ丸め、0.35以上を有声と判定。候補の時系列追跡とチャンク間のスコア合成は無し |
| 分離 | `SeparationService`、`Separation.kt` のOpen-Unmix標準/HQが44.1 kHzにリサンプルしてSTFTを入力。APKには小さなONNXグラフを格納し、重みは初回にモデルごとに取得 |
| 編集・再合成 | `Editing.kt` が推定F0からノートを区切り、補正・ドリフト・モジュレーション・フォルマント・ビブラートの目標を計算。`Processing.render` が原音と目標をJNI経由でTD-PSOLAに渡し、既存の書き出し・A/B試聴に接続 |
| グラフ | `PianoRoll.kt` がCompose Canvasで描画。ズームアウト時に一定間隔でサンプルを拾うため、欠落フレームやカーブの極値を飛ばせた |
| JNI・推論 | `NativeDsp.kt` と `jni.cpp` でPCM、ピッチ・信頼度配列、再合成結果をやり取り。ONNX Runtime Android 1.23.2 は分離とRMVPEで利用済み |

## 実装

- 高速はYIN、高精度はRMVPEで既定、最高精度は新規読み込みでOpen-Unmix HQを選択済みにしてRMVPEの音高追跡を強化する。分離を省略する場合は「ボーカル単体」を指定できる。読み込み音源・分離ボーカル・ボーカル単体と実際のF0エンジンをスタジオに表示する。
- 固定リビジョンのRMVPEを16 kHzモノラルで実行する。STFTとメル前処理を含むONNXの入力は `audio[1, N]`、出力は `[1, T, 360]`。10 msグリッドをソースのPCM時刻へ対応させる。逆相ステレオはチャネル平均のエネルギーを調べ、相殺が強い場合は優勢チャネルを使う。
- 2秒のコアごとに前後480 msまたは640 msの推論文脈を加え、隣接チャンクの重複スコアを合成する。各フレームは最大4個のモデル候補と無声候補をViterbiで評価する。音量閾値と候補の連続性で単発の弱い候補を抑え、オクターブ変更のコストを上げる。分離済み・明示指定のボーカル単体では、連続5フレームの強いYIN周期性も弱い箇所に候補を提供する。
- 生の最大候補とスコア、追跡後のF0と信頼度、編集後の目標ピッチを分けて扱う。無声F0は0のまま。ノート化は経過時間で判定し、短い誤検出やビブラートで分割しにくくした。ピアノロールは無声で線を切り、各間引き区間の極値を時間順で残す。生F0と追跡後F0は各解析結果のホップで描く。
- ONNXセッションは同時に1個に制限して再利用し、12秒使われなければ解放する。分離前にも解放する。入力用の直接バッファをチャンク間で再利用し、JNIは追跡チャンクごとに呼ぶ。キャンセルをORTの実行に伝え、モデル・ランタイム・空きメモリに問題があれば既存YIN・Viterbiで継続する。
- 保存済みの編集用F0、ノートの編集履歴、バックアップ形式を維持した。新しいRMVPE追加解析のキャッシュには世代を付け、旧版の録音比較キャッシュは読み込める。既存プロジェクトの追加解析は編集用のF0とは別に保存する。

## 精度と性能

再現用コマンド。ONNX Runtime 1.23.2、NumPy、C++17コンパイラが必要。音源と正解アノテーションはリポジトリに含めていない。

```sh
scripts/fetch-rmvpe.sh /tmp/pitchline-rmvpe-assets
python3 scripts/benchmark-rmvpe.py /path/to/vocadito.zip /tmp/pitchline-rmvpe-assets/optional-models/rmvpe-scicom-v1.onnx
```

vocadito v3の40クリップ、29人、7言語、817.13秒を同じアノテーション時刻で比較した。低音域から高音域までを含む。性別別の精度は集計していない。前版RMVPEは前版と同じ12 msへの丸めと単一候補閾値を再現した。合成データは弱い85 Hzの基音、ビブラート、しゃくり、跳躍、弱音、高音、フォール、ブレス状のノイズと無音を含む。ミックス版には伴奏と70 msの残響を加えた。長時間版は310秒。第三者のデータとライセンスは公式の記載を参照。[vocadito v3](https://zenodo.org/records/5578807) · [データセット論文](https://arxiv.org/abs/2110.05580)

### 実歌唱40クリップ

| エンジン | RPA | RCA | Overall | 有声Recall | 無声での誤検出 | オクターブ誤検出 | 異常スパイク | 絶対誤差中央値 / 平均 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 従来YIN | 96.03% | 97.18% | 92.36% | 98.33% | 14.78% | 1.149% | 0件 | 2.13 / 27.39 cent |
| 改修前の既定 YIN・Viterbi | 96.21% | 97.00% | 92.86% | 97.62% | 13.66% | 0.788% | 0件 | 2.07 / 16.50 cent |
| 改修前のRMVPE追加解析 | 97.39% | 97.48% | 93.35% | 99.12% | 14.50% | 0.091% | 0件 | 3.73 / 8.95 cent |
| 新しいRMVPE（入力種別未指定） | 97.79% | 97.86% | 93.76% | 99.16% | 14.06% | 0.079% | 0件 | 3.26 / 7.85 cent |
| 新しい強化追跡（入力種別未指定） | 97.70% | 97.77% | 93.87% | 99.05% | 13.57% | 0.074% | 0件 | 3.25 / 7.70 cent |
| 新しいRMVPE（ボーカル単体） | 97.84% | 97.92% | 93.77% | 99.22% | 14.15% | 0.079% | 0件 | 3.26 / 7.84 cent |
| 新しい強化追跡（ボーカル単体） | 97.77% | 97.84% | 93.89% | 99.12% | 13.66% | 0.069% | 0件 | 3.25 / 7.69 cent |

RPAとRCAは正解有声フレームに対する50 cent以内の一致率。RCAはオクターブを同一視し、オクターブ誤検出はRCAのみ一致する割合。Overallは50 cent以内の有声正解と無声正解の合計を全フレームで割った値。絶対cent誤差は正解・推定が共に有声のフレームで集計した。異常スパイクは正解の前後90 cent以内、推定の両隣と300 cent以上乖離し、両隣が90 cent以内という単発の条件。実歌唱サンプルでは該当がなく、スパイク対策は人工的な候補列でも回帰テストした。

### 処理時間とメモリ

Linux x86_64のCPU処理。AMD EPYC 9V74、CPUクォータ4コア相当。ONNXは2スレッド、実歌唱表の時間はモデル初期化を除き、16 kHzへの変換と追跡を含む。ピークRSSはコーパスと合成の両方を実行したプロセス全体。ボーカル単体の測定ではビルドも同時進行していた。Android実機の数値とは別の測定。

| エンジン | 実歌唱の時間 | Real-Time Factor | 310秒ファイルの時間 | ピークRSS |
| --- | ---: | ---: | ---: | ---: |
| 従来YIN | 4.34秒 | 0.0053 | 2.19秒 | 78.2 MiB |
| 改修前の既定 YIN・Viterbi | 6.69秒 | 0.0082 | 2.92秒 | 78.1 MiB |
| 改修前のRMVPE追加解析 | 91.29秒 | 0.1117 | 33.53秒 | 740.9 MiB |
| 新しいRMVPE | 91.45秒 | 0.1119 | 31.18秒 | 740.7 MiB |
| 新しい強化追跡 | 83.72秒 | 0.1025 | 34.05秒 | 740.9 MiB |
| 新しいRMVPE（ボーカル単体） | 125.47秒 | 0.1535 | 66.00秒 | 741.0 MiB |
| 新しい強化追跡（ボーカル単体） | 173.30秒 | 0.2121 | 46.07秒 | 741.1 MiB |

同一チャンク列7回分を繰り返した参考測定では、1、2、4スレッドの中央値がそれぞれ3.072秒、2.587秒、2.714秒。同時実行していた環境の参考値とし、Android ARM64の速度を保証する測定には使わない。CPU 2スレッドを採用し、量子化とNNAPIは採用していない。

Android 17 x86_64エミュレーターの同梱版で1.2秒の音声を解析した。CPUはセッション初期化込みで2.635秒、再利用時は0.102秒。テストプロセス全体の `VmHWM` は907,848 kB（約887 MiB）。同じ入力でXNNPACKをCPUフォールバック付きで登録すると、初期化込みで2.579秒で、CPUと1 Hzを超えて異なるフレームは0件だった。別ランナーでの軽量版の実測は初期化込み1.616秒、再利用時0.117秒、`VmHWM` 887,536 kB。実機での優位性を確認できないため、配布版の既定はCPUを使用する。 [同梱版のAndroid端末テスト](https://github.com/tstyr/pitchline-android/actions/runs/47743115974/job/146378681723) · [軽量版のAndroid端末テスト](https://github.com/tstyr/pitchline-android/actions/runs/47743116019/job/146378681363)

### 正解F0付きの合成テスト

| エンジン | ソロ RPA | 伴奏・残響あり RPA | 310秒ソロ RPA |
| --- | ---: | ---: | ---: |
| 改修前の既定 YIN・Viterbi | 98.94% | 72.39% | 98.81% |
| 改修前のRMVPE追加解析 | 66.55% | 66.90% | 74.97% |
| 新しいRMVPE（入力種別未指定） | 67.79% | 67.96% | 72.39% |
| 新しいRMVPE（ボーカル単体を指定） | 98.41% | 67.96%（単体指定なし） | 98.30% |
| 新しい強化追跡（ボーカル単体を指定） | 98.41% | 69.73%（単体指定なし） | 98.30% |

RMVPE単独では、弱い基音をもつ一部の合成音が無声判定になった。ボーカル単体では周期性の補助で改善した。伴奏ありの数値は分離前の信号。合成の長時間版は同じフレーズを反復している。

合成ソロの内部区間を別に確認した。弱い85 Hzの基音（0.55–1.40秒）は前版RMVPEで0/85フレーム、新しいボーカル単体の解析で85/85フレームを有声と判定した。正解F0とのcent系列の相関はビブラート（1.64–2.30秒）で0.988から0.999、しゃくり（2.48–2.93秒）で0.9993から0.9998、フォール（5.93–6.40秒）で0.9996から1.000へ変化した。単一の合成フレーズでの確認。

## 変更ファイル

| 範囲 | ファイル |
| --- | --- |
| DSPとJNI | `app/src/main/cpp/dsp.cpp`、`dsp.h`、`jni.cpp`、`NativeDsp.kt` |
| 音程解析・保存・進捗 | `Rmvpe.kt`、`ModelDownload.kt`、`Processing.kt`、`SeparationService.kt`、`Project.kt` |
| 編集・比較・画面 | `Editing.kt`、`PianoRoll.kt`、`CurveDecimation.kt`、`MainModel.kt`、`MainActivity.kt`、`StudioPanels.kt`、`Playback.kt`、`VocalComparison.kt`、`EarTraining.kt` |
| テストとベンチマーク | `EditingTest.kt`、`DeviceAudioTest.kt`、`scripts/dsp_test.cpp`、`scripts/pitch-benchmark.cpp`、`scripts/benchmark-rmvpe.py` |
| APKとCI | `app/build.gradle.kts`、`.github/workflows/android.yml`、`scripts/fetch-rmvpe.sh`、`scripts/apk-report.py`、`scripts/test-device.sh`、`README.md`、`THIRD_PARTY_LICENSES.md` |

## 配布と確認

- 対象ブランチは `feature/vocal-analysis-training`。音程解析・エディターの実装コミットは `58505c8210e71d7c12da3b6f79eacd5c71c26dfb`。既存の `main` と applicationId `com.pitchline.android` を維持した。
- CIでネイティブのF0・編集・再合成・分離回帰、DebugとCompactのユニットテスト・Lint、R8を適用したARM64 APKの検査、軽量版と同梱版それぞれのAndroid 17 x86_64端末テスト18件を確認した。端末テストはRMVPEの破損時フォールバック、逆相ステレオのビブラートと無声、元音源と編集結果、Undo、トラック保存・復元も含む。 [配布タグCI](https://github.com/tstyr/pitchline-android/actions/runs/47743115974)
- 開発用APKは `app/build/outputs/apk/debug/app-debug.apk`、配布用の最適化Debug APKは `app/build/outputs/apk/compact/app-compact.apk`。同梱版は `-PpitchlineOfflineAssets=/path/to/assets` を指定して同じビルド種別から生成する。
- GitHub Releasesの成果物とSHA-256は、[v0.7.0-pitch.3](https://github.com/tstyr/pitchline-android/releases/tag/v0.7.0-pitch.3)で確認できる。RMVPE本体は185,845,903バイトで、軽量版では設定から取得し、同梱版では初回に検証して内部ストレージへ展開する。Open-Unmixの重みは両方で初回取得が必要。モデルはAPKのRelease Assetにのみ同梱し、Git履歴には入れていない。[モデルの固定リビジョンとライセンス](https://huggingface.co/Scicom-intl/rmvpe-onnx/tree/df25b8a1296f183d0bd8ddabeb616f0dcbf26d54)

### 公開したAPK

公開タグのコミットは `4e2bcba9ac3ec5c5cd50cba74b85f8fd0e015d4e`。ローカルのDebug・Compactの単体テストは各32件、Lint、ARM64ネイティブビルドも成功した。 [タグCI](https://github.com/tstyr/pitchline-android/actions/runs/47743115974) · [機能ブランチCI](https://github.com/tstyr/pitchline-android/actions/runs/47743116019)

ARM64、Android 9以降、R8最適化済みのDebug署名。両APKの証明書SHA-256は `5597ccdbb6bc833a7b55fdd8719fb7e19441a112377e8facd152c73c91496aa4`。GitHubから再取得し、ファイルのSHA-256と署名を照合した。両APKのネイティブライブラリの16 KiBアラインメントを検査し、同梱版ではRMVPE本体とライセンスを確認した。ワークスペースでの取得先は `/workspace/shared/downloads/`。

| APK | バイト | SHA-256 |
| --- | ---: | --- |
| [軽量版](https://github.com/tstyr/pitchline-android/releases/download/v0.7.0-pitch.3/Pitchline-v0.7.0-pitch.3-arm64-debug.apk) | 11,681,593 | `fdaaf48070c2d44fea3dfdc10b97cd199124ed05df35262c08daec34391a3b17` |
| [RMVPE同梱版](https://github.com/tstyr/pitchline-android/releases/download/v0.7.0-pitch.3/Pitchline-v0.7.0-pitch.3-arm64-offline-debug.apk) | 179,823,898 | `c58f634f6ebd1eff83aa96c940bd53cdfbf965dc0b8832dabc7385eddc334450` |

`v0.6.0-vocal.2` のDebug署名とは証明書が異なるため、上書き更新には対応しない。アンインストールの前にスタジオの設定からプロジェクトをZIPにバックアップし、導入後にライブラリから復元する。

## 未解決の問題

- 伴奏や他の歌声が競合する場合、音源分離の品質によってF0は変わる。合成の伴奏入りテストではYINよりRPAが低い。最高精度モードのHQ分離とRMVPEを合わせた実歌唱評価は行っていない。
- vocaditoは単独歌唱が中心。ファルセット、極端な高音、息の多い歌声、長時間の実際の歌唱を分類した追加評価は未実施。310秒の確認は正解F0のある合成信号で行った。
- ARM64のビルドとELF検査は可能。ARM64実機での起動・熱・メモリ圧・解析速度は未測定。NNAPIと端末別の量子化は未評価。
