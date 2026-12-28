import CoreMediaIO
import Foundation
import NearlaneCamera

// app.nearlane.mac.camera belongs to app.nearlane.mac.
let app = String((Bundle.main.bundleIdentifier ?? "").dropLast(".camera".count))
let camera = try CameraProvider(app: app)
CMIOExtensionProvider.startService(provider: camera.provider)
CFRunLoopRun()
