// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos

/// Counts every kind of PhotoKit collection so album enumeration problems can be diagnosed.
/// Reports counts and subtype codes only, never album titles.
public enum AlbumDiagnostics {
    public struct Report: Codable {
        public let authorization: Int
        public let topLevelUserCollections: Int
        public let topLevelAlbums: Int
        public let topLevelFolders: Int
        public let recursiveAlbums: Int
        public let recursiveFolders: Int
        public let maxFolderDepth: Int
        public let albumsBySubtype: [String: Int]      // .album fetched with .any, grouped by subtype raw value
        public let smartAlbumsBySubtype: [String: Int] // smart albums with their asset counts > 0
        public let sharedAlbums: Int                    // .albumCloudShared
        public let collectionListsBySubtype: [String: Int]
        public let momentsLike: Int
        public let firstAlbumEstimatedCount: Int?
    }

    public static func run() -> Report {
        let top = PHCollectionList.fetchTopLevelUserCollections(with: nil)
        var topAlbums = 0, topFolders = 0
        top.enumerateObjects { c, _, _ in
            if c is PHAssetCollection { topAlbums += 1 } else if c is PHCollectionList { topFolders += 1 }
        }
        var recAlbums = 0, recFolders = 0, maxDepth = 0
        func walk(_ r: PHFetchResult<PHCollection>, depth: Int) {
            maxDepth = max(maxDepth, depth)
            r.enumerateObjects { c, _, _ in
                if let l = c as? PHCollectionList { recFolders += 1; walk(PHCollection.fetchCollections(in: l, options: nil), depth: depth + 1) }
                else if c is PHAssetCollection { recAlbums += 1 }
            }
        }
        walk(top, depth: 0)

        var bySubtype: [String: Int] = [:]
        var firstEstimate: Int?
        PHAssetCollection.fetchAssetCollections(with: .album, subtype: .any, options: nil).enumerateObjects { c, _, _ in
            bySubtype[String(c.assetCollectionSubtype.rawValue), default: 0] += 1
            if firstEstimate == nil { firstEstimate = c.estimatedAssetCount == NSNotFound ? -1 : c.estimatedAssetCount }
        }
        var smart: [String: Int] = [:]
        PHAssetCollection.fetchAssetCollections(with: .smartAlbum, subtype: .any, options: nil).enumerateObjects { c, _, _ in
            // The Hidden smart album is never counted or reported.
            if c.assetCollectionSubtype == .smartAlbumAllHidden { return }
            let n = PHAsset.fetchAssets(in: c, options: nil).count
            if n > 0 { smart[String(c.assetCollectionSubtype.rawValue), default: 0] += n }
        }
        let shared = PHAssetCollection.fetchAssetCollections(with: .album, subtype: .albumCloudShared, options: nil).count
        var lists: [String: Int] = [:]
        PHCollectionList.fetchCollectionLists(with: .folder, subtype: .any, options: nil).enumerateObjects { l, _, _ in
            lists["folder-" + String(l.collectionListSubtype.rawValue), default: 0] += 1
        }
        PHCollectionList.fetchCollectionLists(with: .smartFolder, subtype: .any, options: nil).enumerateObjects { l, _, _ in
            lists["smartFolder-" + String(l.collectionListSubtype.rawValue), default: 0] += 1
        }
        let moments = 0 // .moment collections are unavailable on macOS

        return Report(authorization: PHPhotoLibrary.authorizationStatus(for: .readWrite).rawValue,
                      topLevelUserCollections: top.count, topLevelAlbums: topAlbums, topLevelFolders: topFolders,
                      recursiveAlbums: recAlbums, recursiveFolders: recFolders, maxFolderDepth: maxDepth,
                      albumsBySubtype: bySubtype, smartAlbumsBySubtype: smart, sharedAlbums: shared,
                      collectionListsBySubtype: lists, momentsLike: moments, firstAlbumEstimatedCount: firstEstimate)
    }
}
