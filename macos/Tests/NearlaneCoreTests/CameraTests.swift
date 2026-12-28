import CoreMedia
import CoreMediaIO
import CoreVideo
import Foundation
@testable import NearlaneCamera
import Testing

/// Blue, green, red at a point counted from the top left.
private func color(_ picture: CVPixelBuffer, _ x: Int, _ y: Int) -> [Int] {
    CVPixelBufferLockBaseAddress(picture, .readOnly)
    defer { CVPixelBufferUnlockBaseAddress(picture, .readOnly) }
    let bytes = CVPixelBufferGetBaseAddress(picture)!.assumingMemoryBound(to: UInt8.self) + y * CVPixelBufferGetBytesPerRow(picture) + x * 4
    return (0..<3).map { Int(bytes[$0]) }
}

/// 640x360, red with a green square in the top left corner.
private func marked() throws -> CVPixelBuffer {
    var made: CVPixelBuffer?
    CVPixelBufferCreate(nil, 640, 360, kCVPixelFormatType_32BGRA, [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary, &made)
    let picture = try #require(made)
    CVBufferSetAttachment(picture, kCVImageBufferCGColorSpaceKey, CGColorSpace(name: CGColorSpace.sRGB)!, .shouldPropagate)
    CVPixelBufferLockBaseAddress(picture, [])
    defer { CVPixelBufferUnlockBaseAddress(picture, []) }
    let bytes = CVPixelBufferGetBaseAddress(picture)!.assumingMemoryBound(to: UInt8.self)
    for y in 0..<360 { for x in 0..<640 {
        let at = y * CVPixelBufferGetBytesPerRow(picture) + x * 4, green = x < 100 && y < 100
        bytes[at] = 0; bytes[at + 1] = green ? 255 : 0; bytes[at + 2] = green ? 0 : 255; bytes[at + 3] = 255
    } }
    return picture
}

@Test func webcamPictureIsUprightWithBlackAround() throws {
    let composer = PictureComposer(), picture = try marked()
    let isGreen = { (c: [Int]) in c[1] > 200 && c[2] < 60 }, isRed = { (c: [Int]) in c[2] > 200 && c[1] < 60 }, isBlack = { (c: [Int]) in c.max()! < 10 }
    // Turned clockwise, the marked top left corner goes top right, bottom right, bottom left. Portrait is 607 wide, from 656 to 1263.
    let expected: [(turns: Int, green: (Int, Int))] = [(0, (30, 30)), (1, (1240, 30)), (2, (1890, 1050)), (3, (680, 1050))]
    for (turns, green) in expected {
        let made = composer.fit(picture, turns: turns), result = try #require(made)
        #expect(CVPixelBufferGetWidth(result) == 1920 && CVPixelBufferGetHeight(result) == 1080)
        #expect(isGreen(color(result, green.0, green.1)), "turns \(turns)")
        #expect(isRed(color(result, 960, 540)), "turns \(turns)")
        if turns % 2 == 1 { #expect(isBlack(color(result, 100, 540)) && isBlack(color(result, 1800, 540)), "turns \(turns)") }
    }
}

@Test func webcamHasACameraAndAnInput() throws {
    let camera = try CameraProvider(app: "app.nearlane.mac")
    #expect(camera.provider.devices.count == 1 && camera.device.deviceID == PhoneWebcam.deviceID(app: "app.nearlane.mac"))
    #expect(camera.device.streams.map(\.direction) == [.source, .sink])
    #expect(PhoneWebcam.deviceID(app: "app.nearlane.mac.dev") != PhoneWebcam.deviceID(app: "app.nearlane.mac"))
    // Words are drawn on it, so it isn't one flat color.
    let idle = try #require(CameraProvider.drawIdlePicture())
    #expect((500..<1400).contains { color(idle, $0, 1080 - 590)[0] > 200 })
}

@Test func webcamFeedNeedsTheExtension() { #expect(!PhoneWebcamFeed(app: "not.installed.dev").start() || !PhoneWebcamFeed.devices().isEmpty) }
