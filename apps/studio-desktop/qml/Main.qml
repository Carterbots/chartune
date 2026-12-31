import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Dialogs
import Chartune.Canvas

ApplicationWindow {
    id: window
    width: 1440
    height: 900
    // Leave room for the native controls without side scrolling.
    minimumWidth: 420
    minimumHeight: 240
    visible: true
    title: "chartune Studio — 径音"
    color: window.abyss

    readonly property color abyss: "#0B0D12"
    readonly property color slate: "#141821"
    readonly property color contour: "#232A38"
    readonly property color amber: "#F5B971"
    readonly property color cyan: "#64E3D4"
    readonly property color rainBlue: "#5B8DEF"
    readonly property color textMain: "#F2EFE9"
    readonly property color textDim: "#9AA3B2"
    readonly property color errorColor: "#E57373"
    readonly property int edgeMargin: 16
    readonly property int compactBreakpoint: 880
    readonly property int compactMapHeight: 320
    readonly property bool compactLayout: width < compactBreakpoint

    palette.window: window.slate
    palette.windowText: window.textMain
    palette.base: window.abyss
    palette.alternateBase: window.slate
    palette.text: window.textMain
    palette.button: window.contour
    palette.buttonText: window.textMain
    palette.highlight: window.amber
    palette.highlightedText: window.abyss
    palette.mid: window.contour
    palette.toolTipBase: window.contour
    palette.toolTipText: window.textMain
    palette.disabled.button: window.slate
    palette.disabled.text: window.textDim
    palette.disabled.buttonText: window.textDim
    palette.disabled.windowText: window.textDim

    component ElidingText: Text {
        id: label
        Layout.fillWidth: true
        Layout.minimumWidth: 0
        elide: Text.ElideRight
        maximumLineCount: 1
        textFormat: Text.PlainText
        Accessible.role: Accessible.StaticText
        Accessible.name: label.text
        activeFocusOnTab: truncated

        HoverHandler { id: pointer }
        ToolTip {
            id: details
            parent: label
            visible: label.truncated && (pointer.hovered || label.activeFocus)
            delay: 400
            text: label.text
            width: Math.min(implicitWidth, window.width - 2 * window.edgeMargin)
            contentItem: Text {
                text: details.text
                textFormat: Text.PlainText
                wrapMode: Text.Wrap
                font: details.font
                color: details.palette.toolTipText
            }
        }
    }

    component Divider: Rectangle {
        implicitWidth: 1
        implicitHeight: implicitWidth
        color: window.contour
    }

    component InspectorHeading: RowLayout {
        property alias text: headingLabel.text

        Layout.fillWidth: true
        spacing: 8
        Text {
            id: headingLabel
            color: window.amber
            font.pixelSize: 16
            font.bold: true
        }
        Divider { Layout.fillWidth: true }
    }

    component InspectorList: ListView {
        readonly property real rowWidth: Math.max(0, width - scrollBar.width - spacing)

        Layout.fillWidth: true
        Layout.fillHeight: true
        clip: true
        spacing: 6
        ScrollBar.vertical: ScrollBar {
            id: scrollBar
            palette.mid: window.textDim
            palette.dark: window.textMain
        }
    }

    FolderDialog {
        id: demoFolder
        title: "选择父文件夹，Studio 将在其中新建样例工程"
        onAccepted: {
            demoResult.created = studio.createDemoProject(selectedFolder)
            demoResult.open()
        }
    }

    Dialog {
        id: demoResult
        property bool created: false
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: Math.min(480, parent.width - 24)
        modal: true
        title: created ? "已创建《光径》" : "无法创建或打开样例"
        standardButtons: Dialog.Ok
        contentItem: Label {
            wrapMode: Text.WrapAnywhere
            textFormat: Text.PlainText
            text: demoResult.created
                ? studio.scorePath + "\n\n" + (studio.playbackReady
                    ? "先点“引擎播放”，再点“开始模拟”。沿途会叠加分轨，在转弯处把步速设为 0 并停留 3 秒可以听到混响变化。"
                    : studio.engineStatus)
                  + "\n\n样例坐标仅供模拟。实地行走前请把路线改为已确认安全的步行路线，再导出 .ctune。"
                : studio.engineStatus
        }
    }

    FileDialog {
        id: scoreDialog
        title: "打开 score.json"
        nameFilters: ["空间乐谱 (*.json)", "所有文件 (*)"]
        onAccepted: studio.openScore(selectedFile)
    }

    FileDialog {
        id: newScoreFileDialog
        title: "保存新乐谱（分轨路径相对此文件）"
        fileMode: FileDialog.SaveFile
        defaultSuffix: "json"
        nameFilters: ["空间乐谱 (*.json)"]
        onAccepted: scoreEditor.save(selectedFile)
    }

    Dialog {
        id: scoreEditor
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: Math.min(780, parent.width - 24)
        height: Math.min(600, parent.height - 24)
        modal: true
        closePolicy: Popup.NoAutoClose
        title: creating ? "新建乐谱" : "编辑乐谱"

        property bool creating: false
        property var drafts: ({})
        property int activeSection: 0
        readonly property var keys: ["meta", "route_graph", "music_graph", "triggers"]
        readonly property var hints: [
            "作品 ID、标题、速度和拍号",
            "nodes：id、name、lat、lng、radius_m；edges：from、to、distance_m、polyline（E5 编码或坐标数组）",
            "segments：以乐段 ID 为键；填写 bars、loop_mode、stems 或 pool。单次乐段可指定 outro_segment（已定义乐段 ID）。音频文件路径相对乐谱。",
            '例：[{"id":"enter","type":"zone_enter","target_node":"start","actions":[{"cmd":"goto_segment","segment":"intro"}]}]'
        ]

        function begin(newScore) {
            creating = newScore
            const sections = studio.scoreEditorSections(newScore)
            const editable = {}
            for (const key of keys)
                editable[key] = sections[key]
            drafts = editable
            activeSection = 0
            sectionPicker.currentIndex = 0
            sectionText.text = drafts[keys[0]]
            sectionText.cursorPosition = 0
            saveError.text = ""
            open()
        }

        function selectSection(index) {
            drafts[keys[activeSection]] = sectionText.text
            activeSection = index
            sectionText.text = drafts[keys[index]]
            sectionText.cursorPosition = 0
        }

        function save(fileUrl) {
            drafts[keys[activeSection]] = sectionText.text
            const error = studio.saveScoreSections(drafts, creating, fileUrl)
            if (error === "")
                close()
            else
                saveError.text = error
        }

        contentItem: ColumnLayout {
            spacing: 6
            ComboBox {
                id: sectionPicker
                Layout.fillWidth: true
                model: ["作品信息 · meta", "路线节点与边 · route_graph",
                        "乐段与分轨 · music_graph", "基础触发器 · triggers"]
                onActivated: function(index) { scoreEditor.selectSection(index) }
            }
            Label {
                Layout.fillWidth: true
                text: scoreEditor.hints[scoreEditor.activeSection]
                textFormat: Text.PlainText
                wrapMode: Text.WrapAnywhere
                color: window.textDim
            }
            Button {
                text: "编辑触发条件…"
                visible: scoreEditor.activeSection === 3
                onClicked: {
                    saveError.text = triggerConditions.begin(sectionText.text,
                                                              scoreEditor.drafts.route_graph)
                }
            }
            ScrollView {
                Layout.fillWidth: true
                Layout.fillHeight: true
                clip: true
                TextArea {
                    id: sectionText
                    Accessible.name: sectionPicker.currentText + " JSON"
                    textFormat: TextEdit.PlainText
                    wrapMode: TextEdit.WrapAnywhere
                    font.family: "monospace"
                    selectByMouse: true
                }
            }
            Label {
                id: saveError
                Layout.fillWidth: true
                visible: text.length > 0
                textFormat: Text.PlainText
                wrapMode: Text.WrapAnywhere
                color: window.errorColor
            }
        }
        footer: DialogButtonBox {
            Button {
                text: "放弃编辑"
                DialogButtonBox.buttonRole: DialogButtonBox.ActionRole
                onClicked: scoreEditor.close()
            }
            Button {
                text: scoreEditor.creating ? "选择保存位置…" : "保存"
                DialogButtonBox.buttonRole: DialogButtonBox.ActionRole
                onClicked: {
                    if (scoreEditor.creating)
                        newScoreFileDialog.open()
                    else
                        scoreEditor.save("")
                }
            }
        }
    }

    TriggerConditionsDialog {
        id: triggerConditions
        parent: Overlay.overlay
        onDraftUpdated: function(json) {
            scoreEditor.drafts.triggers = json
            sectionText.text = json
        }
    }

    FileDialog {
        id: exportDialog
        title: "导出 .ctune 空间乐谱包"
        fileMode: FileDialog.SaveFile
        defaultSuffix: "ctune"
        nameFilters: ["空间乐谱包 (*.ctune)"]
        onAccepted: studio.exportPackage(selectedFile)
    }

    ScrollView {
        id: studioScrollView
        anchors.fill: parent
        clip: true
        ScrollBar.horizontal.policy: ScrollBar.AlwaysOff
        ScrollBar.vertical: ScrollBar {
            id: outerVerticalScrollBar
            parent: studioScrollView
            anchors.top: parent.top
            anchors.right: parent.right
            anchors.bottom: parent.bottom
            policy: ScrollBar.AsNeeded
        }

        Flickable {
            id: studioFlickable
            // Keep a stable gutter so showing the bar cannot change Flow wrapping.
            contentWidth: Math.max(0, width - outerVerticalScrollBar.width)
            contentHeight: Math.max(height, Math.ceil(studioPage.Layout.minimumHeight))
            flickableDirection: Flickable.VerticalFlick
            boundsBehavior: Flickable.StopAtBounds
        }
    }

    ColumnLayout {
        id: studioPage
        parent: studioFlickable.contentItem
        width: studioFlickable.contentWidth
        height: studioFlickable.contentHeight
        spacing: 0

        // ---- Header -------------------------------------------------
        Rectangle {
            id: studioHeader
            Layout.fillWidth: true
            Layout.minimumHeight: implicitHeight
            implicitHeight: Math.max(56, headerContent.implicitHeight + 16)
            color: window.slate
            GridLayout {
                id: headerContent
                anchors.fill: parent
                anchors.margins: window.edgeMargin
                anchors.topMargin: 8
                anchors.bottomMargin: 8
                columns: window.compactLayout ? 1 : 3
                columnSpacing: 12
                rowSpacing: 6

                RowLayout {
                    Layout.fillWidth: true
                    spacing: 12
                    Text {
                        text: "chartune Studio"
                        color: window.amber
                        font.pixelSize: 20
                        font.bold: true
                    }
                    ElidingText {
                        text: studio.scoreOpen ? studio.scoreTitle : "未打开乐谱"
                        color: window.textMain
                        font.pixelSize: 14
                        Layout.fillWidth: true
                        Layout.minimumWidth: 0
                        Layout.preferredWidth: Math.min(implicitWidth, 240)
                        Layout.maximumWidth: window.compactLayout ? 240 : 320
                    }
                    Text {
                        visible: studio.scoreOpen
                        text: studio.bpm.toFixed(0) + " BPM · "
                              + (studio.totalDistanceM / 1000).toFixed(2) + " km"
                        color: window.textDim
                        font.pixelSize: 13
                    }
                }
                ElidingText {
                    text: studio.engineStatus
                    color: window.textDim
                    font.pixelSize: 13
                    horizontalAlignment: window.compactLayout ? Text.AlignLeft : Text.AlignRight
                    Layout.fillWidth: true
                    Layout.minimumWidth: 0
                    Layout.preferredWidth: 180
                    Layout.maximumWidth: window.compactLayout ? Infinity : 420
                }
                Flow {
                    Layout.fillWidth: true
                    Layout.minimumWidth: 0
                    Layout.preferredWidth: lintAction.implicitWidth + exportAction.implicitWidth
                                           + openAction.implicitWidth + newAction.implicitWidth
                                           + editAction.implicitWidth + demoAction.implicitWidth + 5 * spacing
                    spacing: 8
                    Button {
                        id: lintAction
                        text: "自动体检"
                        enabled: studio.scoreOpen
                        onClicked: studio.runLint()
                    }
                    Button {
                        id: exportAction
                        text: "导出 .ctune"
                        enabled: studio.scoreOpen
                        onClicked: exportDialog.open()
                    }
                    Button {
                        id: demoAction
                        text: "创建样例…"
                        onClicked: demoFolder.open()
                    }
                    Button {
                        id: newAction
                        text: "新建乐谱"
                        onClicked: scoreEditor.begin(true)
                    }
                    Button {
                        id: editAction
                        text: "编辑乐谱"
                        enabled: studio.scoreOpen
                        onClicked: scoreEditor.begin(false)
                    }
                    Button {
                        id: openAction
                        text: "打开 score.json"
                        onClicked: scoreDialog.open()
                    }
                }
            }
            Divider {
                anchors.left: parent.left
                anchors.right: parent.right
                anchors.bottom: parent.bottom
            }
        }

        // ---- Workspace ----------------------------------------------
        GridLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            columns: window.compactLayout ? 1 : 2
            columnSpacing: 0
            rowSpacing: 0

            CanvasMap {
                id: mapCanvas
                Layout.fillWidth: true
                Layout.fillHeight: !window.compactLayout
                Layout.minimumHeight: window.compactLayout ? window.compactMapHeight : 0
                Layout.preferredHeight: window.compactLayout ? window.compactMapHeight : -1
                Component.onCompleted: studio.attachMap(mapCanvas)
            }

            Rectangle {
                id: inspectorPane
                Layout.fillWidth: window.compactLayout
                Layout.preferredWidth: window.compactLayout ? -1 : Math.max(340, Math.min(400, window.width * 0.30))
                Layout.minimumHeight: (window.compactLayout ? inspectorContent.implicitHeight
                                                             : inspectorContent.Layout.minimumHeight)
                                      + 2 * window.edgeMargin
                Layout.preferredHeight: inspectorContent.implicitHeight + 2 * window.edgeMargin
                Layout.fillHeight: true
                color: window.slate
                ColumnLayout {
                    id: inspectorContent
                    anchors.fill: parent
                    anchors.margins: window.edgeMargin
                    spacing: 8

                    InspectorHeading { text: "米轴编排器" }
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
                    InspectorList {
                        id: segmentList
                        Layout.minimumHeight: 64
                        Layout.preferredHeight: 240
                        Layout.maximumHeight: 240
                        model: studio.segments
                        delegate: Rectangle {
                            required property var modelData
                            width: segmentList.rowWidth
                            height: segmentContent.implicitHeight + 2 * segmentContent.anchors.margins
                            radius: 8
                            color: window.abyss
                            border.color: modelData.id === studio.currentSegment
                                          ? window.cyan : window.contour
                            ColumnLayout {
                                id: segmentContent
                                anchors.fill: parent
                                anchors.margins: 10
                                spacing: 4
                                RowLayout {
                                    Layout.fillWidth: true
                                    spacing: 8
                                    ElidingText {
                                        text: modelData.id
                                        color: window.textMain
                                        font.pixelSize: 13
                                        font.bold: true
                                    }
                                    Text {
                                        text: modelData.bars + " 小节 · "
                                              + modelData.estMeters.toFixed(0) + " m · "
                                              + modelData.estSeconds.toFixed(0) + " s"
                                        color: window.textDim
                                        font.pixelSize: 12
                                    }
                                }
                                Rectangle {
                                    Layout.fillWidth: true
                                    Layout.preferredHeight: 6
                                    radius: height / 2
                                    color: window.contour
                                    Rectangle {
                                        width: Math.min(parent.width, Math.max(24, modelData.estMeters))
                                        height: parent.height
                                        radius: height / 2
                                        color: window.amber
                                        opacity: 0.85
                                    }
                                }
                                ElidingText {
                                    text: modelData.loopMode
                                          + (modelData.stems ? " · 分轨 " + modelData.stems.replace(/\n/g, ", ") : "")
                                          + (modelData.pool ? " · 变奏池 " + modelData.pool.replace(/\n/g, ", ") : "")
                                    color: window.textDim
                                    font.pixelSize: 11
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

                    InspectorHeading { text: "路线节点" }
                    InspectorList {
                        id: nodeList
                        Layout.minimumHeight: 42
                        Layout.preferredHeight: 150
                        Layout.maximumHeight: 150
                        model: studio.nodes
                        delegate: ColumnLayout {
                            required property var modelData
                            width: nodeList.rowWidth
                            spacing: 2
                            ElidingText {
                                text: modelData.name || modelData.id
                                color: modelData.id === studio.nearestNode
                                       ? window.amber : window.textMain
                                font.pixelSize: 13
                            }
                            RowLayout {
                                Layout.fillWidth: true
                                spacing: 8
                                Text {
                                    text: "围栏 " + modelData.radiusM.toFixed(0)
                                          + " m · 迟滞 +" + modelData.hysteresisM.toFixed(0) + " m"
                                    color: window.textDim
                                    font.pixelSize: 12
                                }
                                ElidingText {
                                    visible: text.length > 0
                                    text: modelData.role
                                    color: window.textDim
                                    font.pixelSize: 12
                                }
                            }
                        }
                    }

                    InspectorHeading { text: "触发器检查器" }
                    InspectorList {
                        id: triggerList
                        Layout.minimumHeight: 42
                        Layout.preferredHeight: 120
                        Layout.maximumHeight: 120
                        model: studio.triggers
                        delegate: ColumnLayout {
                            required property var modelData
                            width: triggerList.rowWidth
                            spacing: 2
                            RowLayout {
                                Layout.fillWidth: true
                                spacing: 8
                                ElidingText {
                                    text: modelData.id
                                    color: window.textMain
                                    font.pixelSize: 13
                                }
                                ElidingText {
                                    text: modelData.type
                                    color: window.textDim
                                    font.pixelSize: 12
                                    Layout.fillWidth: false
                                    Layout.preferredWidth: Math.min(implicitWidth, triggerList.rowWidth / 2)
                                }
                            }
                            ElidingText {
                                text: (modelData.targetNode
                                       ? "节点 " + modelData.targetNode + " · " : "")
                                      + modelData.detail
                                color: window.textDim
                                font.pixelSize: 12
                            }
                        }
                    }

                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 8
                        Text {
                            text: "自动体检"
                            color: window.amber
                            font.pixelSize: 16
                            font.bold: true
                        }
                        Divider { Layout.fillWidth: true }
                        Text {
                            text: studio.scoreOpen
                                  ? studio.lintErrorCount + " 错误 · "
                                    + studio.lintWarningCount + " 警告"
                                  : ""
                            color: studio.lintErrorCount > 0
                                   ? window.errorColor : window.cyan
                            font.pixelSize: 12
                        }
                    }
                    InspectorList {
                        id: lintList
                        Layout.minimumHeight: 96
                        Layout.preferredHeight: 160
                        model: studio.lintIssues
                        delegate: RowLayout {
                            required property var modelData
                            width: lintList.rowWidth
                            spacing: 8
                            Text {
                                text: modelData.severity === "error" ? "✕"
                                      : modelData.severity === "warning"
                                        ? "!" : "i"
                                color: modelData.severity === "error"
                                       ? window.errorColor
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
                            visible: studio.scoreOpen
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
            id: simulationFooter
            readonly property int verticalMargin: 10

            Layout.fillWidth: true
            Layout.minimumHeight: implicitHeight
            implicitHeight: footerContent.implicitHeight + 2 * verticalMargin
            color: window.slate
            ColumnLayout {
                id: footerContent
                anchors.fill: parent
                anchors.leftMargin: window.edgeMargin
                anchors.rightMargin: window.edgeMargin
                anchors.topMargin: parent.verticalMargin
                anchors.bottomMargin: parent.verticalMargin
                spacing: 8

                Flow {
                    id: simulationControls
                    readonly property real rowHeight: Math.max(transport.implicitHeight,
                                                                weather.implicitHeight,
                                                                walkSpeed.implicitHeight,
                                                                simulationTime.implicitHeight)
                    Layout.fillWidth: true
                    spacing: 12

                    RowLayout {
                        id: transport
                        width: Math.min(implicitWidth, simulationControls.width)
                        height: simulationControls.rowHeight
                        Button {
                            text: studio.simulating ? "暂停模拟" : "开始模拟"
                            enabled: studio.scoreOpen
                            onClicked: studio.simulating
                                       ? studio.pauseSimulation()
                                       : studio.startSimulation()
                        }
                        Button {
                            text: "重置预览"
                            enabled: studio.scoreOpen
                            onClicked: studio.resetWalker()
                        }
                        Button {
                            text: studio.playing ? "停止引擎" : "引擎播放"
                            enabled: studio.playbackReady
                            onClicked: studio.togglePlayback()
                        }
                    }
                    RowLayout {
                        id: walkSpeed
                        width: Math.min(implicitWidth, simulationControls.width)
                        height: simulationControls.rowHeight
                        spacing: 8
                        Text {
                            id: walkerStatus
                            readonly property string routeMeters: studio.routeLengthM.toFixed(0)
                            text: "行人 " + studio.walkerDistanceM.toFixed(0)
                                  + " / " + routeMeters + " m"
                            color: window.amber
                            font.pixelSize: 13
                            Layout.preferredWidth: walkerMetrics.advanceWidth
                        }
                        TextMetrics {
                            id: walkerMetrics
                            font: walkerStatus.font
                            text: "行人 " + walkerStatus.routeMeters + " / " + walkerStatus.routeMeters + " m"
                        }
                        Text {
                            id: speedLabel
                            text: "步速 " + studio.walkerSpeedKmh.toFixed(1) + " km/h"
                            color: window.textDim
                            font.pixelSize: 12
                            Layout.preferredWidth: speedMetrics.advanceWidth
                        }
                        TextMetrics {
                            id: speedMetrics
                            font: speedLabel.font
                            text: "步速 " + speedSlider.to.toFixed(1) + " km/h"
                        }
                        Slider {
                            id: speedSlider
                            Layout.preferredWidth: 128
                            from: 0; to: 12; stepSize: 0.1
                            value: studio.walkerSpeedKmh
                            onMoved: studio.walkerSpeedKmh = value
                        }
                    }
                    RowLayout {
                        id: routeChoice
                        width: Math.min(implicitWidth, simulationControls.width)
                        spacing: 8
                        Text { text: "分支"; color: window.textDim; font.pixelSize: 12 }
                        ComboBox {
                            enabled: studio.routeChoices.length > 1
                            model: studio.routeChoices
                            currentIndex: studio.routeChoiceIndex
                            onActivated: studio.selectRouteChoice(currentIndex)
                        }
                    }
                    RowLayout {
                        id: weather
                        width: Math.min(implicitWidth, simulationControls.width)
                        height: simulationControls.rowHeight
                        spacing: 8
                        Text { text: "天气"; color: window.textDim; font.pixelSize: 12 }
                        ComboBox {
                            palette.dark: window.textDim
                            // Index maps 1:1 onto ctune_weather_code_t.
                            model: ["未知", "晴", "多云", "阴", "雨", "雪", "雾", "雷雨"]
                            currentIndex: studio.weatherCode
                            onActivated: studio.weatherCode = currentIndex
                        }
                    }
                    RowLayout {
                        id: simulationTime
                        width: Math.min(implicitWidth, simulationControls.width)
                        height: simulationControls.rowHeight
                        spacing: 8
                        Text {
                            id: timeLabel
                            text: "模拟时刻 " + studio.simulatedHourUtc.toFixed(1) + " UTC"
                            color: window.textDim
                            font.pixelSize: 12
                            Layout.preferredWidth: timeMetrics.advanceWidth
                        }
                        TextMetrics {
                            id: timeMetrics
                            font: timeLabel.font
                            text: "模拟时刻 " + timeSlider.to.toFixed(1) + " UTC"
                        }
                        Slider {
                            id: timeSlider
                            Layout.preferredWidth: 128
                            from: 0; to: 24; stepSize: 0.25
                            value: studio.simulatedHourUtc
                            onMoved: studio.simulatedHourUtc = value
                        }
                    }
                }

                Flow {
                    Layout.fillWidth: true
                    spacing: 14
                    RowLayout {
                        width: Math.min(implicitWidth, simulationControls.width)
                        spacing: 8
                        ElidingText {
                            text: "当前乐段 " + (studio.currentSegment || "—")
                            color: window.textMain
                            font.pixelSize: 13
                            Layout.preferredWidth: Math.min(implicitWidth, 200)
                            Layout.maximumWidth: 200
                        }
                        Text {
                            text: studio.currentSegment
                                  ? "小节 " + (studio.barIndex + 1) + " · 拍 " + (studio.beatInBar + 1)
                                  : "小节 — · 拍 —"
                            color: window.textDim
                            font.pixelSize: 13
                        }
                    }
                    RowLayout {
                        width: Math.min(implicitWidth, simulationControls.width)
                        spacing: 8
                        ElidingText {
                            text: "最近节点 " + (studio.nearestNode || "—")
                            color: window.textDim
                            font.pixelSize: 13
                            Layout.preferredWidth: Math.min(implicitWidth, 180)
                            Layout.maximumWidth: 180
                        }
                        Text {
                            text: studio.nearestNode ? studio.distanceToNearestM.toFixed(0) + " m" : "—"
                            color: window.textDim
                            font.pixelSize: 13
                        }
                    }
                    Text {
                        text: studio.peerDistanceM >= 0
                              ? "同伴距离 " + studio.peerDistanceM.toFixed(0) + " m"
                              : "同伴距离 —"
                        color: window.cyan
                        font.pixelSize: 13
                    }
                    Text {
                        text: studio.playbackReady
                              ? "混响 " + (studio.reverbWet * 100).toFixed(0) + "%"
                              : "混响 —"
                        color: window.textDim
                        font.pixelSize: 13
                    }
                    Text {
                        text: studio.playbackReady
                              ? "太阳高度 " + studio.sunAltitudeDeg.toFixed(1)
                                + "° · 方位 " + studio.sunAzimuthDeg.toFixed(0)
                                + "° · " + studio.sunPhase
                              : "太阳状态 —"
                        color: window.rainBlue
                        font.pixelSize: 13
                    }
                }
            }
        }
    }
}
