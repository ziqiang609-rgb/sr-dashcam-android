4 个识别模型文件不进仓库，由 GitHub Actions 构建时下载放入本目录，App 内可切换对比：
1. detect.tflite — EfficientDet-Lite2（COCO int8，448x448，自带后处理，默认）
   来源 TFHub：https://tfhub.dev/tensorflow/lite-model/efficientdet/lite2/detection/metadata/1?lite-format=tflite
   注意：MediaPipe 版 efficientdet_lite2.tflite 无后处理输出，不能直接用。
2. efficientdet_lite0.tflite — EfficientDet-Lite0（320x320，自带后处理）
   来源：https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/object_detection/android/lite-model_efficientdet_lite0_detection_metadata_1.tflite
3. ssd_mobilenet.tflite — SSD MobileNet v1（300x300，自带后处理）
   来源 zip 解出 detect.tflite 改名：https://storage.googleapis.com/download.tensorflow.org/models/tflite/coco_ssd_mobilenet_v1_1.0_quant_2018_06_29.zip
   注意：该 zip 的 labelmap.txt 第一行是 "???"，按行号取标签会错位一格；代码用硬编码类别映射，不用 labelmap。
4. yolov8n.tflite — YOLOv8n float32（640x640，无 NMS，原始输出 [1,84,8400]，App 内解码）
   来源：https://huggingface.co/hugocornellier/pose_detection-models/resolve/main/yolov8n_float32.tflite
本地构建时请手动下载以上 4 个文件放到这里。
