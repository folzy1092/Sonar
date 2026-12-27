import SwiftUI

struct LibraryFolderSheet: View {
    struct Request: Identifiable {
        let id = UUID()
        let owner: ListeningSession
        let moving: LibraryFolders.Item?
    }
    let request: Request
    let open: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(SettingsStore.self) private var settings
    @State private var path = [String]()
    @State private var moving: LibraryFolders.Item?
    @State private var source: LibraryFolders?
    @State private var moveSource: LibraryFolders?
    @State private var parent: String?
    @State private var undo: LibraryFolders.Edit?
    @State private var renaming: String?
    @State private var deleting: String?
    @State private var draft = ""
    @State private var naming = false
    @State private var changed = false

    private var valid: Bool { request.owner == .current }
    private var store: PlaylistStore { .shared }
    private var folders: LibraryFolders { .init(settings.folderRows) }

    var body: some View {
        let model = folders
        NavigationStack(path: $path) {
            page(nil, model)
                .navigationDestination(for: String.self) { id in page(id, model) }
        }
        .onAppear {
            if let item = request.moving, moveSource == nil { beginMove(item, model) }
        }
        .onChange(of: valid, initial: true) { _, ok in if !ok { dismiss() } }
        .onChange(of: model) { _, next in
            if let id = path.last { path = ancestors(of: id, in: next) }
        }
        .alert(t(renaming == nil ? "Новая папка" : "Переименовать"), isPresented: $naming) {
            TextField(t("Название папки"), text: $draft)
            Button(t("Сохранить")) {
                guard let source else { return }
                if let renaming { commit(source.rename(renaming, to: draft)) }
                else {
                    let id = UUID().uuidString.lowercased()
                    let picking = moving != nil
                    commit(source.create(draft, in: parent, id: id), continued: picking)
                    if picking && !changed { path = ancestors(of: id, in: folders) }
                }
            }
            .disabled(!validName)
            Button(t("Отмена"), role: .cancel) {}
        }
        .confirmationDialog(t("Удалить папку?"), isPresented: Binding(
            get: { deleting != nil }, set: { if !$0 { deleting = nil } }
        ), titleVisibility: .visible, presenting: deleting) { id in
            Button(t("Удалить"), role: .destructive) { commit(source?.remove(id)) }
            Button(t("Отмена"), role: .cancel) {}
        } message: { _ in
            Text(t("Содержимое вернётся в «Все плейлисты»."))
        }
    }

    private var validName: Bool {
        let clean = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, LibraryFolders.Field.name("").accepts(clean) else { return false }
        return renaming.flatMap { source?.names[$0] } != clean
    }

    private func ancestors(of id: String, in model: LibraryFolders) -> [String] {
        guard model.names[id] != nil else { return [] }
        var ids = [id], cursor = model.parents[id]
        while let item = cursor { ids.append(item); cursor = model.parents[item] }
        return ids.reversed()
    }

    private func beginMove(_ item: LibraryFolders.Item, _ model: LibraryFolders) {
        changed = false
        moveSource = model
        moving = item
        path = []
    }

    private func commit(_ edit: LibraryFolders.Edit?, isUndo: Bool = false, continued: Bool = false) {
        guard valid, let edit, settings.applyFolderEdit(edit, owner: settings.folderOwner) else {
            changed = true
            undo = nil
            moving = nil
            return
        }
        changed = false
        undo = isUndo ? nil : edit.undo
        if !continued { moving = nil }
    }

    private func name(_ id: String?, _ model: LibraryFolders) {
        source = model
        parent = path.last
        renaming = id
        draft = id.flatMap { model.names[$0] } ?? ""
        naming = true
    }

    private func move(_ item: LibraryFolders.Item, to id: String?) {
        guard let moveSource else { return }
        if case let .playlist(pid) = item, store.playlist(pid) == nil { commit(nil); return }
        let fresh = folders
        guard fresh.location(item) == moveSource.location(item) else { commit(nil); return }
        commit(fresh.move(item, to: id))
    }

    private func page(_ id: String?, _ model: LibraryFolders) -> some View {
        let title = id.flatMap { model.names[$0] } ?? t("Все плейлисты")
        let children = model.children(id).filter { target in
            moving.map { model.canMove($0, to: target) } ?? true
        }
        let lists = store.playlists.filter { model.playlists[$0.id] == id }
        return ScrollView {
            LazyVStack(alignment: .leading, spacing: Sp.s3) {
                if valid {
                    if changed {
                        Text(t("Папки изменились на другом устройстве. Повтори действие."))
                            .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    }
                    if let item = moving {
                        HStack {
                            Text(itemTitle(item, model)).sonarFont(.body, weight: .medium)
                            Spacer()
                            Button(t("Отмена")) { moving = nil }
                        }
                        Button(t("Переместить сюда")) { move(item, to: id) }
                            .frame(minHeight: 44)
                            .disabled(model.location(item) == id || !model.canMove(item, to: id))
                    }
                    ForEach(children, id: \.self) { folder in
                        line(.folder(folder), model) { path.append(folder) }
                    }
                    if moving == nil {
                        ForEach(lists) { list in
                            line(.playlist(list.id), model) {
                                guard valid, store.playlist(list.id) != nil else { return }
                                dismiss()
                                open(list.id)
                            }
                        }
                        if children.isEmpty && lists.isEmpty {
                            Text(t("Пока пусто")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                        }
                    }
                }
            }
            .foregroundStyle(Theme.text)
            .padding(Theme.gutter)
        }
        .safeAreaInset(edge: .bottom) {
            if let undo, moving == nil {
                Button(t("Отменить")) { commit(undo, isUndo: true) }
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .background(.regularMaterial)
            }
        }
        .background(Theme.background)
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                CircleButton(icon: .plus, label: t("Новая папка")) { name(nil, model) }
            }
            ToolbarItem(placement: .topBarTrailing) {
                CircleButton(icon: .close, label: t("Закрыть")) { dismiss() }.keyboardShortcut(.cancelAction)
            }
        }
    }

    private func itemTitle(_ item: LibraryFolders.Item, _ model: LibraryFolders) -> String {
        switch item {
        case let .folder(id): model.names[id] ?? ""
        case let .playlist(id): store.playlist(id)?.name ?? ""
        }
    }

    private func line(_ item: LibraryFolders.Item, _ model: LibraryFolders, activate: @escaping () -> Void) -> some View {
        HStack(spacing: Sp.s2) {
            Button(action: activate) {
                HStack(spacing: Sp.s3) {
                    if case .folder = item { SonarIcon(.library, size: 24) }
                    else { SonarIcon(.layers, size: 24) }
                    Text(itemTitle(item, model)).sonarFont(.body, weight: .medium)
                        .multilineTextAlignment(.leading)
                    Spacer(minLength: 0)
                    SonarIcon(.chevronRight, size: 14)
                }
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }.buttonStyle(PressableStyle())
            if moving == nil {
                if case let .folder(id) = item {
                    Menu {
                        Button(t("Переместить в папку")) { beginMove(item, model) }
                        Button(t("Переименовать")) { name(id, model) }
                        Button(t("Удалить"), role: .destructive) {
                            source = model
                            deleting = id
                        }
                    } label: {
                        SonarIcon(.more, size: 20).frame(width: 44, height: 44).contentShape(Rectangle())
                    }
                    .accessibilityLabel(t("Папки") + " · " + itemTitle(item, model))
                } else {
                    CircleButton(icon: .library, label: t("Переместить в папку") + " · " + itemTitle(item, model)) {
                        beginMove(item, model)
                    }
                }
            }
        }
        .padding(.horizontal, Sp.s3)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius))
    }
}
