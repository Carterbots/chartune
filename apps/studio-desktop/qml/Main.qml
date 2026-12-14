import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Dialogs
import Chartune.Canvas

ApplicationWindow {
    id: window
    width: 1440
    height: 900
    visible: true
    title: "chartune Studio — 径音"
    color: "#0B0D12"

    readonly property color abyss: "#0B0D12"
    readonly property color slate: "#141821"
    readonly property color contour: "#232A38"
    readonly property color amber: "#F5B971"
    readonly property color cyan: "#64E3D4"
    readonly property color rainBlue: "#5B8DEF"
    readonly property color textMain: "#E8E6DF"
    readonly property color textDim: "#9AA3B2"

    FileDialog {
        id: scoreDialog
        title: "打开 score.json"
        nameFilters: ["空间乐谱 (*.json)", "所有文件 (*)"]
        onAccepted: studio.openScore(selectedFile)
    }

    FileDialog {
        id: exportDialog
        title: "导出 .ctune 空间乐谱包"
        fileMode: FileDialog.SaveFile
        defaultSuffix: "ctune"
        nameFilters: ["空间乐谱包 (*.ctune)"]
        onAccepted: studio.exportPackage(selectedFile)
    }

    ColumnLayout {
        anchors.fill: parent
        spacing: 0

        // ---- Header -------------------------------------------------
        Rectangle {
            Layout.fillWidth: true
            Layout.preferredHeight: 56
            color: window.slate
            RowLayout {
                anchors.fill: parent
                anchors.leftMargin: 16
                anchors.rightMargin: 16
                spacing: 16
                Text {
                    text: "chartune Studio"
                    color: window.amber
                    font.pixelSize: 20
                    font.bold: true
                }
                Text {
                    text: studio.sceneLoaded
                          ? studio.scoreTitle + " · " + studio.bpm.toFixed(0)
                            + " BPM · " + (studio.totalDistanceM / 1000).toFixed(2) + " km"
                          : "未打开乐谱"
                    color: window.textMain
                    font.pixelSize: 14
                }
                Item { Layout.fillWidth: true }
                Text {
                    text: studio.engineStatus
                    color: window.textDim
                    font.pixelSize: 13
                    elide: Text.ElideRight
                    Layout.maximumWidth: 520
                }
                Button {
                    text: "自动体检"
                    enabled: studio.sceneLoaded
                    onClicked: studio.runLint()
                }
                Button {
                    text: "导出 .ctune"
                    enabled: studio.sceneLoaded
                    onClicked: exportDialog.open()
                }
                Button {
                    text: "打开 score.json"
                    onClicked: scoreDialog.open()
                }
            }
        }

        // ---- Workspace ----------------------------------------------
        RowLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            spacing: 0

            CanvasMap {
                id: mapCanvas
                Layout.fillWidth: true
                Layout.fillHeight: true
                Component.onCompleted: studio.attachMap(mapCanvas)
            }

            Rectangle {
                Layout.preferredWidth: 400
                Layout.fillHeight: true
                color: window.slate
                ColumnLayout {
                    anchors.fill: parent
                    anchors.margins: 14
                    spacing: 12

                    Text {
                        text: "米轴编排器"
                        color: window.amber
                        font.pixelSize: 16
                        font.bold: true
                    }
                    RowLayout {
                        Text {
                            text: "参考步速 " + studio.referenceSpeedKmh.toFixed(1) + " km/h"
                            color: window.textDim
                            font.pixelSize: 12
                        }
                        Slider {
                            Layout.fillWidth: true
                            from: 2.0; to: 8.0; stepSize: 0.1
                            value: studio.referenceSpeedKmh
                            onMoved: studio.referenceSpeedKmh = value
                        }
                    }
                    ListView {
                        Layout.fillWidth: true
                        Layout.preferredHeight: 240
                        clip: true
                        spacing: 8
                        model: studio.segments
                        delegate: Rectangle {
                            required property var modelData
                            width: ListView.view.width
                            height: 64
                            radius: 8
                            color: window.abyss
                            border.color: modelData.id === studio.currentSegment
                                          ? window.cyan : window.contour
                            ColumnLayout {
                                anchors.fill: parent
                                anchors.margins: 10
                                spacing: 4
                                RowLayout {
                                    Text {
                                        text: modelData.id
                                        color: window.textMain
                                        font.pixelSize: 13
                                        font.bold: true
                                    }
                                    Item { Layout.fillWidth: true }
                                    Text {
                                        text: modelData.bars + " 小节 · "
                                              + modelData.estMeters.toFixed(0) + " m · "
                                              + modelData.estSeconds.toFixed(0) + " s"
                                        color: window.textDim
                                        font.pixelSize: 12
                                    }
                                }
                                Rectangle {
                                    Layout.preferredHeight: 6
                                    Layout.preferredWidth: Math.max(
                                        24, Math.min(360, modelData.estMeters))
                                    radius: 3
                                    color: window.amber
                                    opacity: 0.85
                                }
                                Text {
                                    text: modelData.loopMode
                                          + (modelData.stems ? " · 分轨 " + modelData.stems.replace(/\n/g, ", ") : "")
                                          + (modelData.pool ? " · 变奏池 " + modelData.pool.replace(/\n/g, ", ") : "")
                                    color: window.textDim
                                    font.pixelSize: 11
                                    elide: Text.ElideRight
                                    Layout.fillWidth: true
                                }
                            }
                        }
                        Text {
                            anchors.centerIn: parent
                            visible: studio.segments.length === 0
                            text: "打开乐谱后显示乐段"
                            color: window.textDim
                        }
                    }

                    Text {
                        text: "路线节点"
                        color: window.amber
                        font.pixelSize: 16
                        font.bold: true
                    }
                    ListView {
                        Layout.fillWidth: true
                        Layout.preferredHeight: 150
                        clip: true
                        spacing: 6
                        model: studio.nodes
                        delegate: RowLayout {
                            required property var modelData
                            width: ListView.view.width
                            Text {
                                text: modelData.name || modelData.id
                                color: modelData.id === studio.nearestNode
                                       ? window.cyan : window.textMain
                                font.pixelSize: 13
                            }
                            Item { Layout.fillWidth: true }
                            Text {
                                text: "围栏 " + modelData.radiusM.toFixed(0)
                                      + " m · 迟滞 +" + modelData.hysteresisM.toFixed(0) + " m"
                                      + (modelData.role ? " · " + modelData.role : "")
                                color: window.textDim
                                font.pixelSize: 12
                            }
                        }
                    }

                    Text {
                        text: "触发器检查器"
                        color: window.amber
                        font.pixelSize: 16
                        font.bold: true
                    }
                    ListView {
                        Layout.fillWidth: true
                        Layout.preferredHeight: 120
                        clip: true
                        spacing: 6
                        model: studio.triggers
                        delegate: ColumnLayout {
                            required property var modelData
                            width: ListView.view.width
                            spacing: 2
                            Text {
                                text: modelData.id + " · " + modelData.type
                                color: window.textMain
                                font.pixelSize: 13
                            }
                            Text {
                                text: (modelData.targetNode
                                       ? "节点 " + modelData.targetNode + " · " : "")
                                      + modelData.detail
                                color: window.textDim
                                font.pixelSize: 12
                                elide: Text.ElideRight
                                Layout.fillWidth: true
                            }
                        }
                    }

                    RowLayout {
                        Text {
                            text: "自动体检"
                            color: window.amber
                            font.pixelSize: 16
                            font.bold: true
                        }
                        Item { Layout.fillWidth: true }
                        Text {
                            text: studio.sceneLoaded
                                  ? studio.lintErrorCount + " 错误 · "
                                    + studio.lintWarningCount + " 警告"
                                  : ""
                            color: studio.lintErrorCount > 0
                                   ? "#E36D6D" : window.cyan
                            font.pixelSize: 12
                        }
                    }
                    ListView {
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        clip: true
                        spacing: 6
                        model: studio.lintIssues
                        delegate: RowLayout {
                            required property var modelData
                            width: ListView.view.width
                            spacing: 8
                            Text {
                                text: modelData.severity === "error" ? "✕"
                                      : modelData.severity === "warning"
                                        ? "!" : "i"
                                color: modelData.severity === "error"
                                       ? "#E36D6D"
                                       : modelData.severity === "warning"
                                         ? window.amber : window.rainBlue
                                font.pixelSize: 13
                                font.bold: true
                            }
                            Text {
                                text: modelData.message
                                color: window.textMain
                                font.pixelSize: 12
                                wrapMode: Text.Wrap
                                Layout.fillWidth: true
                            }
                        }
                        Text {
                            anchors.centerIn: parent
                            visible: studio.sceneLoaded
                                     && studio.lintIssues.length === 0
                            text: "体检通过，可导出 .ctune"
                            color: window.cyan
                            font.pixelSize: 12
                        }
                    }
                }
            }
        }

        // ---- Simulation control bar ---------------------------------
        Rectangle {
            Layout.fillWidth: true
            Layout.preferredHeight: 118
            color: window.slate
            ColumnLayout {
                anchors.fill: parent
                anchors.leftMargin: 16
                anchors.rightMargin: 16
                anchors.topMargin: 10
                anchors.bottomMargin: 10
                spacing: 8

                RowLayout {
                    spacing: 12
                    Button {
                        text: studio.simulating ? "暂停模拟" : "开始模拟"
                        enabled: studio.sceneLoaded
                        onClicked: studio.simulating
                                   ? studio.pauseSimulation()
                                   : studio.startSimulation()
                    }
                    Button {
                        text: "重置行人"
                        enabled: studio.sceneLoaded
                        onClicked: studio.resetWalker()
                    }
                    Button {
                        text: studio.playing ? "停止引擎" : "引擎播放"
                        enabled: studio.sceneLoaded
                        onClicked: studio.togglePlayback()
                    }
                    Text {
                        text: "行人 " + studio.walkerDistanceM.toFixed(0)
                              + " / " + studio.routeLengthM.toFixed(0) + " m"
                        color: window.cyan
                        font.pixelSize: 13
                    }
                    Text {
                        text: "步速 " + studio.walkerSpeedKmh.toFixed(1) + " km/h"
                        color: window.textDim
                        font.pixelSize: 12
                    }
                    Slider {
                        Layout.preferredWidth: 160
                        from: 0; to: 12; stepSize: 0.1
                        value: studio.walkerSpeedKmh
                        onMoved: studio.walkerSpeedKmh = value
                    }
                    Text { text: "天气"; color: window.textDim; font.pixelSize: 12 }
                    ComboBox {
                        // Index maps 1:1 onto ctune_weather_code_t.
                        model: ["未知", "晴", "多云", "阴", "雨", "雪", "雾", "雷雨"]
                        currentIndex: studio.weatherCode
                        onActivated: studio.weatherCode = currentIndex
                    }
                    Text {
                        text: "模拟时刻 " + studio.simulatedHourUtc.toFixed(1) + " UTC"
                        color: window.textDim
                        font.pixelSize: 12
                    }
                    Slider {
                        Layout.preferredWidth: 160
                        from: 0; to: 24; stepSize: 0.25
                        value: studio.simulatedHourUtc
                        onMoved: studio.simulatedHourUtc = value
                    }
                    Item { Layout.fillWidth: true }
                }

                RowLayout {
                    spacing: 18
                    Text {
                        text: "当前乐段 " + (studio.currentSegment || "—")
                        color: window.textMain
                        font.pixelSize: 13
                    }
                    Text {
                        text: "小节 " + studio.barIndex + " · 拍 " + (studio.beatInBar + 1)
                        color: window.textDim
                        font.pixelSize: 13
                    }
                    Text {
                        text: "最近节点 " + (studio.nearestNode || "—") + " · "
                              + studio.distanceToNearestM.toFixed(0) + " m"
                        color: window.textDim
                        font.pixelSize: 13
                    }
                    Text {
                        text: studio.peerDistanceM >= 0
                              ? "同伴距离 " + studio.peerDistanceM.toFixed(0) + " m"
                              : "同伴距离 —"
                        color: window.amber
                        font.pixelSize: 13
                    }
                    Text {
                        text: "混响 " + (studio.reverbWet * 100).toFixed(0) + "%"
                        color: window.textDim
                        font.pixelSize: 13
                    }
                    Text {
                        text: "太阳高度 " + studio.sunAltitudeDeg.toFixed(1)
                              + "° · 方位 " + studio.sunAzimuthDeg.toFixed(0)
                              + "° · " + studio.sunPhase
                        color: window.rainBlue
                        font.pixelSize: 13
                    }
                    Item { Layout.fillWidth: true }
                }
            }
        }
    }
}
