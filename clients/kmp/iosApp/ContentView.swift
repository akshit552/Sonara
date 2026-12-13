import ExhaleShared
import SwiftUI
import UIKit

struct ContentView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        IosMusicControllerKt.iosMusicController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
