#!/usr/bin/env swift
import AppKit

// Reuse the Android launcher note geometry; no third-party artwork or fonts.
let output = CommandLine.arguments.dropFirst().first ?? "apps/ios/TwoCentsPlayer/Resources/Assets.xcassets/AppIcon.appiconset/AppIcon.png"
let context = CGContext(data: nil, width: 1024, height: 1024, bitsPerComponent: 8, bytesPerRow: 4096,
    space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
NSGraphicsContext.saveGraphicsState()
NSGraphicsContext.current = NSGraphicsContext(cgContext: context, flipped: false)
NSColor(calibratedRed: 11/255, green: 9/255, blue: 18/255, alpha: 1).setFill()
NSBezierPath(rect: NSRect(x: 0, y: 0, width: 1024, height: 1024)).fill()
var transform = AffineTransform(translationByX: -40, byY: 1064)
transform.scale(10)
transform.scale(x: 1, y: -1)
let path = NSBezierPath()
path.move(to: NSPoint(x: 54, y: 28)); path.line(to: NSPoint(x: 54, y: 62))
path.curve(to: NSPoint(x: 49, y: 61), controlPoint1: NSPoint(x: 52.5, y: 61.3), controlPoint2: NSPoint(x: 50.8, y: 61))
path.curve(to: NSPoint(x: 41, y: 67), controlPoint1: NSPoint(x: 44.6, y: 61), controlPoint2: NSPoint(x: 41, y: 63.7))
path.curve(to: NSPoint(x: 49, y: 73), controlPoint1: NSPoint(x: 41, y: 70.3), controlPoint2: NSPoint(x: 44.6, y: 73))
path.curve(to: NSPoint(x: 57, y: 67), controlPoint1: NSPoint(x: 53.4, y: 73), controlPoint2: NSPoint(x: 57, y: 70.3))
path.line(to: NSPoint(x: 57, y: 40)); path.line(to: NSPoint(x: 67, y: 37)); path.line(to: NSPoint(x: 67, y: 55))
path.curve(to: NSPoint(x: 62, y: 54), controlPoint1: NSPoint(x: 65.5, y: 54.3), controlPoint2: NSPoint(x: 63.8, y: 54))
path.curve(to: NSPoint(x: 54, y: 60), controlPoint1: NSPoint(x: 57.6, y: 54), controlPoint2: NSPoint(x: 54, y: 56.7))
path.curve(to: NSPoint(x: 62, y: 66), controlPoint1: NSPoint(x: 54, y: 63.3), controlPoint2: NSPoint(x: 57.6, y: 66))
path.curve(to: NSPoint(x: 70, y: 60), controlPoint1: NSPoint(x: 66.4, y: 66), controlPoint2: NSPoint(x: 70, y: 63.3))
path.line(to: NSPoint(x: 70, y: 28)); path.close()
path.transform(using: transform)
NSColor(calibratedRed: 112/255, green: 229/255, blue: 181/255, alpha: 1).setFill(); path.fill()
NSGraphicsContext.restoreGraphicsState()
let url = URL(fileURLWithPath: output)
try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
let bitmap = NSBitmapImageRep(cgImage: context.makeImage()!)
try bitmap.representation(using: .png, properties: [:])!.write(to: url)
