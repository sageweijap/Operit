# ci/keystore — Pinned debug signing key

`debug.keystore` 是**固定**的 debug 簽名金鑰，供 GitHub Actions 建置使用。

## 為什麼需要固定

GitHub Actions 每次 run 都是全新 runner，AGP 若找不到 debug.keystore 會在
`~/.android/` 自動隨機生成一把。隨機金鑰造成每次 CI 產出的 APK 簽名都不同，
裝置上覆蓋安裝舊版 CI build 時會被系統以
`INSTALL_FAILED_UPDATE_INCOMPATIBLE (signatures do not match)` 拒絕。

固定金鑰後，所有 CI build 簽名一致，可永久覆蓋安裝（僅限 debug 建置；
正式 release 仍應使用私密金鑰，切勿把 release keystore 提交到任何 repo）。

## 參數

| 項目 | 值 |
| --- | --- |
| 別名 | `androiddebugkey` |
| 密碼 | `android`（store 與 key 相同，Android debug 慣例） |
| 演算法 | RSA 2048-bit |
| Subject | `CN=Android Debug, O=Android, C=US` |
| 有效期 | 30 年（生成於 2026-12） |

## 部署方式

`.github/workflows/android-build-arm32.yml` 的 `Deploy pinned debug keystore`
步驟會把它複製到 `$HOME/.android/debug.keystore`（AGP 預設路徑），
零 gradle 改動、零上游 merge 衝突。

## 重新生成（僅在金鑰洩漏時）

```bash
openssl req -x509 -newkey rsa:2048 -keyout key.pem -out cert.pem \
  -days 10950 -nodes -subj "/CN=Android Debug/O=Android/C=US"
openssl pkcs12 -export -in cert.pem -inkey key.pem \
  -out debug.keystore -name androiddebugkey -passout pass:android
```

注意：換金鑰 = 換簽名，裝置上需先解除安裝舊版才能安裝新包。
