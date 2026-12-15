detect.tflite 与 labelmap.txt 不进仓库，由 GitHub Actions 构建时下载放入本目录。
模型：EfficientDet-Lite2（COCO，int8 量化，448x448 输入，自带检测后处理），
来源 TFHub：https://tfhub.dev/tensorflow/lite-model/efficientdet/lite2/detection/metadata/1?lite-format=tflite
本地构建时请手动下载该文件改名为 detect.tflite，并从其尾部 zip 结构中解出 labelmap.txt，一并放到这里。
注意：MediaPipe 版 efficientdet_lite2.tflite 无后处理输出，不能直接用。
