import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Dialog {
    id: editor
    title: "触发条件"
    anchors.centerIn: parent
    width: Math.min(540, parent.width - 24)
    height: Math.min(640, parent.height - 24)
    modal: true
    closePolicy: Popup.NoAutoClose
    signal draftUpdated(string json)

    property string initialForm: ""
    readonly property bool modified: formSnapshot() !== initialForm

    function formSnapshot() {
        return JSON.stringify([
            edgePicker.currentIndex, directionPicker.currentIndex,
            progressStart.text, progressEnd.text, speedMin.text, speedMax.text,
            weatherField.text, sunField.text, dwellField.text, dwellSpeed.text
        ])
    }
    property var triggerDraft: []
    property var edges: []
    readonly property var directions: ["", "any", "forward", "reverse"]
    readonly property var weatherCodes: ["any", "unknown", "clear", "cloudy", "overcast",
                                         "rain", "snow", "fog", "thunderstorm"]
    readonly property var sunPhases: ["any", "night", "dawn", "day", "dusk"]

    function objectValue(value) {
        return value !== null && typeof value === "object" && !Array.isArray(value)
    }

    // Return an error to the score editor without touching its draft.
    function begin(triggerJson, routeJson) {
        let triggers, route
        try {
            triggers = JSON.parse(triggerJson)
            route = JSON.parse(routeJson)
        } catch (error) {
            return "请先修正 triggers 和 route_graph 的 JSON：" + error.message
        }
        if (!Array.isArray(triggers) || triggers.some(value => !objectValue(value)))
            return "triggers 必须是触发器对象数组。"
        if (!triggers.length)
            return "请先在 JSON 中添加触发器，再编辑其条件。"
        if (!objectValue(route) || (route.edges !== undefined && !Array.isArray(route.edges)))
            return "route_graph 必须是对象，edges 须为数组。"

        const options = []
        for (const edge of (route.edges || [])) {
            if (objectValue(edge) && typeof edge.from === "string" && edge.from &&
                    typeof edge.to === "string" && edge.to && edge.from !== edge.to &&
                    !options.some(value => value.from === edge.from && value.to === edge.to)) {
                options.push({ from: edge.from, to: edge.to })
            }
        }
        edges = options
        triggerDraft = triggers
        triggerPicker.model = triggers.map((trigger, i) =>
            (i + 1) + ". " + (typeof trigger.id === "string" && trigger.id ? trigger.id : "未命名")
            + " · " + (typeof trigger.type === "string" && trigger.type ? trigger.type : "未知类型"))
        triggerPicker.currentIndex = 0
        loadSelected()
        open()
        return ""
    }

    function rangeText(value, index) {
        if (value === undefined) return ""
        if (!Array.isArray(value) || value.length !== 2) return "不合法"
        return value[index] === null ? "不合法" : String(value[index])
    }

    function numberOrEmpty(value) {
        if (value === undefined) return ""
        return value === null ? "不合法" : String(value)
    }

    function listText(value) {
        if (value === undefined) return ""
        return Array.isArray(value) && value.length ? value.join(", ") : "不合法"
    }

    function loadSelected() {
        const trigger = triggerDraft[triggerPicker.currentIndex]
        if (!trigger) return
        const value = trigger.conditions
        const conditions = objectValue(value) ? value : {}
        const opts = edges.map(edge => edge.from + " → " + edge.to)
        let index = 0
        if (conditions.edge !== undefined) {
            index = objectValue(conditions.edge)
                  ? edges.findIndex(edge => edge.from === conditions.edge.from && edge.to === conditions.edge.to) + 1
                  : 0
            if (index === 0) index = opts.push("原条件引用无效边，请重新选择")
        }
        edgePicker.model = ["不限路线边"].concat(opts)
        edgePicker.currentIndex = index
        progressStart.text = rangeText(conditions.progress_m, 0)
        progressEnd.text = rangeText(conditions.progress_m, 1)
        speedMin.text = rangeText(conditions.speed_mps, 0)
        speedMax.text = rangeText(conditions.speed_mps, 1)
        directionPicker.currentIndex = conditions.direction === undefined ? 0
                                     : directions.indexOf(conditions.direction)
        weatherField.text = listText(conditions.weather)
        sunField.text = listText(conditions.sun_phase)
        dwellField.text = numberOrEmpty(conditions.stationary_ms)
        dwellSpeed.text = numberOrEmpty(conditions.stationary_speed_mps)
        initialForm = formSnapshot()
        errorLabel.text = value === undefined || value === null || objectValue(value)
            ? "" : "此触发器的 conditions 不是对象，请先在 JSON 中修正。"
    }

    function numeric(value, label) {
        const str = value.trim()
        if (!/^(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$/.test(str)
                || !isFinite(Number(str)))
            throw new Error(label + "必须为非负数。")
        return Number(str)
    }

    function readRange(minText, maxText, label) {
        if (!minText.trim() && !maxText.trim()) return undefined
        const lo = numeric(minText, label + "下限")
        const hi = numeric(maxText, label + "上限")
        if (lo > hi) throw new Error(label + "下限不能大于上限。")
        return [lo, hi]
    }

    function readList(value, allowed, label) {
        if (!value.trim()) return undefined
        const result = []
        for (const token of value.split(/[,，]/)) {
            const code = token.trim()
            if (!allowed.includes(code)) throw new Error(label + "包含不支持的值。")
            if (!result.includes(code)) result.push(code)
        }
        return result
    }

    function applyToDraft() {
        const trigger = triggerDraft[triggerPicker.currentIndex]
        if (!trigger) return
        try {
            if (trigger.conditions !== undefined && trigger.conditions !== null &&
                    !objectValue(trigger.conditions))
                throw new Error("请先在 JSON 中修正 conditions。")
            // Validate before touching the draft. Unknown conditions, trigger
            // actions and all other fields are preserved.
            if (edgePicker.currentIndex < 0 || edgePicker.currentIndex > edges.length)
                throw new Error("请选择有效路线边，或选择不限路线边。")
            const edge = edgePicker.currentIndex === 0 ? undefined : edges[edgePicker.currentIndex - 1]
            const progress = readRange(progressStart.text, progressEnd.text, "边内进度")
            if (trigger.type === "route_progress" && progress === undefined)
                throw new Error("route_progress 必须填写边内进度范围。")
            const speed = readRange(speedMin.text, speedMax.text, "速度")
            if (directionPicker.currentIndex < 0) throw new Error("请选择有效方向。")
            const weather = readList(weatherField.text, weatherCodes, "天气")
            const sun = readList(sunField.text, sunPhases, "太阳时段")
            let dwell, slow
            if (dwellField.text.trim()) {
                if (trigger.type !== "zone_enter" && trigger.type !== "route_progress")
                    throw new Error("驻足仅支持 zone_enter 和 route_progress。")
                dwell = numeric(dwellField.text, "驻足时长")
                if (dwell > 86400000 || Math.floor(dwell) !== dwell)
                    throw new Error("驻足时长须为 0 至 86400000 的整数毫秒。")
            }
            if (dwellSpeed.text.trim()) {
                if (!(dwell > 0)) throw new Error("正数驻足时长才能设置驻足速度上限。")
                slow = numeric(dwellSpeed.text, "驻足速度上限")
            }
            const conditions = objectValue(trigger.conditions) ? trigger.conditions : {}
            const values = { edge: edge, progress_m: progress, speed_mps: speed,
                direction: directions[directionPicker.currentIndex] || undefined,
                weather: weather, sun_phase: sun, stationary_ms: dwell, stationary_speed_mps: slow }
            for (const key of Object.keys(values)) {
                if (values[key] === undefined) delete conditions[key]
                else if (key === "edge" && objectValue(conditions.edge)) {
                    conditions.edge.from = edge.from
                    conditions.edge.to = edge.to
                } else conditions[key] = values[key]
            }
            if (Object.keys(conditions).length) trigger.conditions = conditions
            else delete trigger.conditions
            editor.draftUpdated(JSON.stringify(triggerDraft, null, 2))
            close()
        } catch (error) {
            errorLabel.text = error.message
        }
    }

    contentItem: ColumnLayout {
        Label {
            text: editor.modified ? "应用或还原当前修改后，可切换触发器。" : "选择要编辑的触发器"
            Layout.fillWidth: true
            wrapMode: Text.Wrap
        }
        RowLayout {
            Layout.fillWidth: true
            ComboBox {
                id: triggerPicker
                Layout.fillWidth: true
                Layout.minimumWidth: 0
                Accessible.name: "触发器"
                enabled: !editor.modified
                onActivated: editor.loadSelected()
            }
            Button {
                text: "还原条件"
                enabled: editor.modified
                onClicked: editor.loadSelected()
            }
        }
        ScrollView {
            id: formScroll
            Layout.fillWidth: true
            Layout.fillHeight: true
            contentWidth: availableWidth
            clip: true
            ColumnLayout {
                width: formScroll.availableWidth
                Label { text: "有向路线边" }
                ComboBox { id: edgePicker; Layout.fillWidth: true; Accessible.name: "有向路线边" }
                Label { text: "边内进度（米）" }
                RowLayout {
                    TextField { id: progressStart; Layout.fillWidth: true; placeholderText: "起点"; Accessible.name: "进度起点（米）" }
                    TextField { id: progressEnd; Layout.fillWidth: true; placeholderText: "终点"; Accessible.name: "进度终点（米）" }
                }
                Label { text: "方向" }
                ComboBox {
                    id: directionPicker
                    Layout.fillWidth: true
                    model: ["不限制", "任意方向", "正向 · forward", "反向 · reverse"]
                    Accessible.name: "方向"
                }
                Label { text: "速度范围（米/秒）" }
                RowLayout {
                    TextField { id: speedMin; Layout.fillWidth: true; placeholderText: "最小速度"; Accessible.name: placeholderText }
                    TextField { id: speedMax; Layout.fillWidth: true; placeholderText: "最大速度"; Accessible.name: placeholderText }
                }
                Label { text: "天气（逗号分隔，留空不限）" }
                TextField { id: weatherField; Layout.fillWidth: true; Accessible.name: "天气"; placeholderText: "clear, rain" }
                Label { text: editor.weatherCodes.join(", "); wrapMode: Text.Wrap; Layout.fillWidth: true; opacity: 0.7 }
                Label { text: "太阳时段（逗号分隔，留空不限）" }
                TextField { id: sunField; Layout.fillWidth: true; Accessible.name: "太阳时段"; placeholderText: "dawn, dusk" }
                Label { text: editor.sunPhases.join(", "); wrapMode: Text.Wrap; Layout.fillWidth: true; opacity: 0.7 }
                Label { text: "连续驻足（zone_enter / route_progress）"; Layout.fillWidth: true; wrapMode: Text.Wrap }
                TextField { id: dwellField; Layout.fillWidth: true; placeholderText: "时长（毫秒，0 为关闭）"; Accessible.name: placeholderText }
                TextField { id: dwellSpeed; Layout.fillWidth: true; placeholderText: "速度上限（米/秒，默认 0.5）"; Accessible.name: placeholderText }
            }
        }
        Label {
            id: errorLabel
            Layout.fillWidth: true
            visible: text.length > 0
            color: "#E57373"
            textFormat: Text.PlainText
            wrapMode: Text.WrapAnywhere
        }
    }
    footer: DialogButtonBox {
        Button { text: "取消"; DialogButtonBox.buttonRole: DialogButtonBox.ActionRole; onClicked: editor.close() }
        Button { text: "应用到草稿"; enabled: editor.modified; DialogButtonBox.buttonRole: DialogButtonBox.ActionRole; onClicked: editor.applyToDraft() }
    }
}
