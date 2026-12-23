(() => {
    if (window.__jellyfinShortVideoMenuInstalled) return;
    window.__jellyfinShortVideoMenuInstalled = true;

    const ACTION_ATTR = 'data-jellyfin-short-video';

    const getLabel = () => {
        try {
            return window.NativeInterface.getShortVideoMenuLabel() || 'Play short video';
        } catch (error) {
            return 'Play short video';
        }
    };

    const isFolderItem = (item) =>
        item.dataset.isfolder === 'true' ||
        item.dataset.type === 'CollectionFolder' ||
        item.dataset.type === 'Folder';

    const getFolderFromItem = (item) => {
        if (!item || !item.dataset.id || !isFolderItem(item)) return null;
        const labelElement = item.querySelector('.cardText a, .listItemBodyText');
        const name = (
            labelElement?.textContent ||
            item.querySelector('[aria-label]')?.getAttribute('aria-label') ||
            ''
        ).trim();
        return {
            id: item.dataset.id,
            type: item.dataset.type || '',
            name,
        };
    };

    const getSelectedFolder = () => {
        const checked = document.querySelectorAll('input.chkItemSelect:checked');
        if (checked.length !== 1) return null;
        return getFolderFromItem(checked[0].closest('[data-id]'));
    };

    const getTopParentId = () => {
        const query = window.location.hash.split('?')[1];
        if (!query) return '';
        return new URLSearchParams(query).get('topParentId') || '';
    };

    const createActionButton = (selected) => {
        const button = document.createElement('button');
        button.type = 'button';
        button.className = 'listItem listItem-button actionSheetMenuItem actionsheet-xlargeFont emby-button';
        button.setAttribute(ACTION_ATTR, 'true');

        const icon = document.createElement('span');
        icon.className = 'actionsheetMenuItemIcon listItemIcon listItemIcon-transparent material-icons play_circle_outline';
        icon.setAttribute('aria-hidden', 'true');

        const body = document.createElement('div');
        body.className = 'listItemBody actionsheetListItemBody';
        const text = document.createElement('div');
        text.className = 'listItemBodyText actionSheetItemText';
        text.textContent = getLabel();
        body.appendChild(text);
        button.append(icon, body);

        button.addEventListener('click', () => {
            const isLibrary = selected.type === 'CollectionFolder';
            const libraryId = isLibrary ? selected.id : (getTopParentId() || selected.id);
            const folderId = isLibrary ? '' : selected.id;

            document.querySelector('.btnCloseSelectionPanel')?.click();
            try {
                window.NativeInterface.openShortVideo(libraryId, folderId, selected.name);
            } catch (error) {
                console.error('Failed to open short video', error);
            }
        });
        return button;
    };

    let menuFolder = null;

    const syncActionSheet = () => {
        const scroller = document.querySelector('.actionSheet .actionSheetScroller');
        if (!scroller) return;

        const isMultiSelectMenu = !!scroller.querySelector('[data-id="selectall"]');
        const selected = isMultiSelectMenu ? getSelectedFolder() : menuFolder;
        const existing = scroller.querySelector(`[${ACTION_ATTR}]`);

        if (!selected) {
            existing?.remove();
            return;
        }
        if (existing) return;

        scroller.appendChild(createActionButton(selected));
    };

    let scheduled = false;
    const scheduleSync = () => {
        if (scheduled) return;
        scheduled = true;
        setTimeout(() => {
            scheduled = false;
            syncActionSheet();
        }, 0);
    };

    const start = () => {
        if (!document.body) {
            setTimeout(start, 50);
            return;
        }
        new MutationObserver((mutations) => {
            for (const mutation of mutations) {
                if (mutation.type !== 'childList') continue;
                for (const node of [...mutation.addedNodes, ...mutation.removedNodes]) {
                    if (node.nodeType !== 1) continue;
                    if (
                        node.matches('.actionSheet, .actionSheetContent, .actionSheetScroller') ||
                        node.querySelector?.('.actionSheet, .actionSheetContent, .actionSheetScroller')
                    ) {
                        scheduleSync();
                        return;
                    }
                }
            }
        }).observe(document.body, { childList: true, subtree: true });
        window.addEventListener('hashchange', scheduleSync);
        document.addEventListener('click', (event) => {
            const menuButton = event.target.closest?.('[data-action="menu"]');
            menuFolder = menuButton
                ? getFolderFromItem(menuButton.closest('[data-id]'))
                : null;
            scheduleSync();
        }, true);
        scheduleSync();
    };

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', start);
    } else {
        start();
    }
})();
