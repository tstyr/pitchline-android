# Third-party notices

Bundled license texts are in [app/src/main/assets/licenses](app/src/main/assets/licenses) and are included in the APK.

| Component | Version / source | License |
| --- | --- | --- |
| Android Gradle Plugin | 8.11.1 | [Apache-2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| Gradle and Wrapper | 8.13 | [Apache-2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| AndroidX, Jetpack Compose, Material icons | Compose BOM 2025.05.01, Activity 1.10.1, Lifecycle 2.9.1 | [Apache-2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| Kotlin, Coroutines, Serialization | 2.1.21, 1.10.2, 1.8.1 | [Apache-2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| ONNX Runtime Android | 1.25.1 | [MIT](app/src/main/assets/licenses/ONNX-Runtime.txt) and [third-party notices](app/src/main/assets/licenses/ONNX-Runtime-ThirdPartyNotices.txt) |
| Open-Unmix checkpoint and network architecture | [UMX](https://doi.org/10.5281/zenodo.3370486), [UMXHQ](https://doi.org/10.5281/zenodo.3370489) | [MIT](app/src/main/assets/licenses/Open-Unmix.txt) |
| ML Kit Japanese Text Recognition | [Google Play services 16.0.2](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) | [ML Kit terms](https://developers.google.com/ml-kit/terms) |
| RMVPE ONNX (optional model) | [Scicom export](https://huggingface.co/Scicom-intl/rmvpe-onnx/tree/df25b8a1296f183d0bd8ddabeb616f0dcbf26d54) | [MIT](https://huggingface.co/Scicom-intl/rmvpe-onnx/blob/df25b8a1296f183d0bd8ddabeb616f0dcbf26d54/LICENSE), [original Apache-2.0](https://huggingface.co/Scicom-intl/rmvpe-onnx/blob/df25b8a1296f183d0bd8ddabeb616f0dcbf26d54/LICENSE-RMVPE-original) |
| JUnit 4 (tests) | 4.13.2 | [EPL-1.0](https://junit.org/junit4/license.html) |

The FFT, YIN-based detector, resampler and PSOLA renderer are implemented in Pitchline. Android platform media libraries are used through public SDK APIs. Small ONNX graphs shipped with the app use the official unmodified Open-Unmix checkpoint files as external tensor data. The app downloads the identical weights from the [Pitchline GitHub mirror](https://github.com/tstyr/pitchline-android/releases/tag/models-v1), with Zenodo as a fallback, and verifies the original SHA-256 before use. The mirror includes the MIT copyright and permission notices. PyTorch and python-onnx tooling are used for graph generation and empirical verification on the development machine.

The compact APK fetches RMVPE from Scicom’s pinned revision when requested. The separate offline APK includes the identical, SHA-256-verified model and both upstream license notices. The model card attributes the RVC weights to liujing04, 源文雨 and Ftps, and credits Dream-High for the original implementation. The optional Japanese OCR models remain a separate Google Play services download.
