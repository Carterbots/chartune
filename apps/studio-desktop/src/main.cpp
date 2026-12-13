#include <QGuiApplication>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickStyle>

#include "CanvasMapAdapter.h"
#include "StudioController.h"

int main(int argc, char* argv[]) {
    QGuiApplication app(argc, argv);
    QGuiApplication::setOrganizationName(QStringLiteral("chartune"));
    QGuiApplication::setApplicationName(QStringLiteral("chartune Studio"));
    QQuickStyle::setStyle(QStringLiteral("Basic"));

    /* The canvas is the default MapAdapter implementation; a MapLibre
     * build registers its adapter item under the same QML name so
     * Main.qml and StudioController stay unchanged. */
    qmlRegisterType<CanvasMapAdapter>("Chartune.Canvas", 1, 0, "CanvasMap");

    StudioController controller;
    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty(QStringLiteral("studio"),
                                             &controller);
    engine.loadFromModule("Chartune.Studio", "Main");
    if (engine.rootObjects().isEmpty()) return 1;
    return app.exec();
}
