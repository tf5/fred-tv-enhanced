import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:open_tv/native_bridge.dart';
import 'package:open_tv/bottom_nav.dart';
import 'package:open_tv/channel_tile.dart';
import 'package:open_tv/loading.dart';
import 'package:open_tv/models/channel.dart';
import 'package:open_tv/models/filters.dart';
import 'package:open_tv/models/home_manager.dart';
import 'package:open_tv/models/id_data.dart';
import 'package:open_tv/models/no_push_animation_material_page_route.dart';
import 'package:open_tv/models/node.dart';
import 'package:open_tv/models/node_type.dart';
import 'package:open_tv/models/sort_type.dart';
import 'package:open_tv/models/view_type.dart';
import 'package:open_tv/select_dialog.dart';
import 'package:open_tv/error.dart';
import 'package:open_tv/utils.dart';
import 'package:path_provider/path_provider.dart';

class Home extends StatefulWidget {
  final HomeManager home;
  final bool firstLaunch;
  final bool tvMode;
  const Home({
    super.key,
    required this.home,
    this.firstLaunch = false,
    this.tvMode = false,
  });
  @override
  State<Home> createState() => _HomeState();
}

class _HomeState extends State<Home> {
  Timer? _debounce;
  bool reachedMax = true;
  final int pageSize = 36;
  List<Channel> channels = [];
  TextEditingController searchController = TextEditingController();
  final FocusNode _searchFocusNode = FocusNode();
  final FocusNode _keywordsFocusNode = FocusNode(skipTraversal: true);
  final FocusNode _sortFocusNode = FocusNode(skipTraversal: true);
  final ScrollController _scrollController = ScrollController();
  int currentlyFocusedChannel = 0;
  bool isLoading = false;
  int _loadGeneration = 0;
  bool _favoriteGroups = false;
  int? previousScroll;
  bool scrolledDeepEnough = false;

  @override
  void initState() {
    super.initState();
    _scrollController.addListener(_scrollListener);
    _searchFocusNode.onKey = _handleSearchRawKey;
    _keywordsFocusNode.onKeyEvent = _handleKeywordsKeyEvent;
    _sortFocusNode.onKeyEvent = _handleSortKeyEvent;
    initializeAsync();
  }

  Future<void> initializeAsync() async {
    if (widget.home.filters.viewType == ViewType.favorites) {
      try {
        final directory = await getApplicationSupportDirectory();
        final file = File('${directory.path}/favorite-section.txt');
        final groups = await file.exists() && (await file.readAsString()) == 'groups';
        if (!mounted) return;
        setState(() => _favoriteGroups = groups);
      } catch (_) {
        // Keep the default tab when the preference cannot be read.
      }
    }
    if (widget.home.filters.sourceIds == null) {
      final sources = await NativeBridge.instance.getEnabledSourcesMinimal();
      if (!mounted) return;
      widget.home.filters.sourceIds = sources;
    }
    if (widget.home.filters.mediaTypes == null ||
        widget.home.filters.sort == null) {
      final settings = await NativeBridge.instance.getSettings();
      if (!mounted) return;
      widget.home.filters.mediaTypes ??= settings.getMediaTypes();
      widget.home.filters.sort ??= settings.defaultSort;
    }

    await load();
    if (!mounted) return;
    if (widget.firstLaunch) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) Utils.maybeShowWhatsNew(context);
      });
    }
  }

  void showSortDialog() {
    showDialog(
      barrierDismissible: true,
      context: context,
      builder: (context) => SelectDialog(
        title: "Sort by",
        data: SortType.values
            .map((x) => IdData(id: x.index, data: sortTypeToString(x)))
            .toList(),
        action: (sort) {
          setState(() {
            widget.home.filters.sort = SortType.values[sort];
          });
          Navigator.of(context).pop();
          load(false);
        },
        previouslySelectedId: widget.home.filters.sort?.index,
      ),
    );
  }

  void scrollToTop() {
    _scrollController.animateTo(
      0,
      duration: const Duration(milliseconds: 500),
      curve: Curves.easeInOut,
    );
  }

  Future<void> load([bool more = false]) async {
    if (!mounted || (more && (isLoading || reachedMax))) return;
    final generation = more ? _loadGeneration : ++_loadGeneration;
    final filters = widget.home.filters;
    final page = more ? filters.page + 1 : 1;
    isLoading = true;
    if (!more) reachedMax = true;

    try {
      final result = await NativeBridge.instance.getChannels(
        filters,
        pageNumber: page,
        favoriteGroups: filters.viewType == ViewType.favorites && _favoriteGroups,
      );
      if (!mounted || generation != _loadGeneration) return;
      setState(() {
        filters.page = page;
        if (more) {
          channels.addAll(result);
        } else {
          channels = result;
        }
        reachedMax = result.length < pageSize;
      });
    } catch (error, stackTrace) {
      if (mounted && generation == _loadGeneration) {
        await Error.handleError('$error\n\n-- Dart Stack Trace --\n$stackTrace');
      }
    } finally {
      if (generation == _loadGeneration) isLoading = false;
    }
  }

  Future<void> selectFavoriteSection(bool groups) async {
    if (_favoriteGroups == groups) return;
    setState(() {
      _favoriteGroups = groups;
      channels = [];
      currentlyFocusedChannel = 0;
      reachedMax = true;
    });
    if (_scrollController.hasClients) _scrollController.jumpTo(0);
    unawaited(load());
    try {
      final directory = await getApplicationSupportDirectory();
      await File('${directory.path}/favorite-section.txt').writeAsString(groups ? 'groups' : 'channels');
    } catch (_) {
      // The selected section still works for the current session.
    }
  }

  @override
  void dispose() {
    _scrollController.dispose();
    _debounce?.cancel();
    searchController.dispose();
    _searchFocusNode.dispose();
    _keywordsFocusNode.dispose();
    _sortFocusNode.dispose();
    super.dispose();
  }

  void _scrollListener() {
    if (!mounted || !_scrollController.hasClients) return;
    final bool shouldShow = _scrollController.offset > 200;

    if (scrolledDeepEnough != shouldShow) {
      setState(() => scrolledDeepEnough = shouldShow);
    }

    if (_scrollController.position.pixels >=
        _scrollController.position.maxScrollExtent * 0.75) {
      unawaited(load(true));
    }
  }

  void clearSearch() {
    widget.home.filters.query = null;
    searchController.clear();
  }

  bool _focusChannelsBelow() {
    return FocusScope.of(context).focusInDirection(TraversalDirection.down);
  }

  static const int _androidFlagSoftKeyboard = 0x2;

  bool _isFromSoftKeyboard(RawKeyEvent event) {
    final data = event.data;
    return data is RawKeyEventDataAndroid &&
        (data.flags & _androidFlagSoftKeyboard) != 0;
  }

  KeyEventResult _handleSearchRawKey(FocusNode node, RawKeyEvent event) {
    if (_isFromSoftKeyboard(event)) {
      return KeyEventResult.ignored;
    }
    if (event is RawKeyDownEvent) {
      final key = event.logicalKey;
      if (key == LogicalKeyboardKey.escape ||
          key == LogicalKeyboardKey.goBack) {
        bool moved = FocusScope.of(
          context,
        ).focusInDirection(TraversalDirection.down);
        if (!moved) {
          node.unfocus();
        }
        return KeyEventResult.handled;
      }
      if (key == LogicalKeyboardKey.arrowDown) {
        bool moved = FocusScope.of(
          context,
        ).focusInDirection(TraversalDirection.down);
        if (moved) {
          return KeyEventResult.handled;
        }
      }
      if (key == LogicalKeyboardKey.arrowRight) {
        _keywordsFocusNode.requestFocus();
        return KeyEventResult.handled;
      }
    }
    return KeyEventResult.ignored;
  }

  KeyEventResult _handleKeywordsKeyEvent(FocusNode node, KeyEvent event) {
    if (event is KeyDownEvent) {
      final key = event.logicalKey;
      if (key == LogicalKeyboardKey.arrowLeft) {
        _searchFocusNode.requestFocus();
        searchController.selection = TextSelection.fromPosition(
          TextPosition(offset: searchController.text.length),
        );
        return KeyEventResult.handled;
      }
      if (key == LogicalKeyboardKey.arrowRight) {
        _sortFocusNode.requestFocus();
        return KeyEventResult.handled;
      }
      if (key == LogicalKeyboardKey.arrowDown) {
        bool moved = FocusScope.of(
          context,
        ).focusInDirection(TraversalDirection.down);
        if (moved) {
          return KeyEventResult.handled;
        }
      }
    }
    return KeyEventResult.ignored;
  }

  KeyEventResult _handleSortKeyEvent(FocusNode node, KeyEvent event) {
    if (event is KeyDownEvent) {
      final key = event.logicalKey;
      if (key == LogicalKeyboardKey.arrowLeft) {
        _keywordsFocusNode.requestFocus();
        return KeyEventResult.handled;
      }
      if (key == LogicalKeyboardKey.arrowDown) {
        bool moved = FocusScope.of(
          context,
        ).focusInDirection(TraversalDirection.down);
        if (moved) {
          return KeyEventResult.handled;
        }
      }
    }
    return KeyEventResult.ignored;
  }

  ViewType getStartingView() {
    if (widget.home.filters.groupId != null) {
      return ViewType.categories;
    }
    return widget.home.filters.viewType;
  }

  void updateViewMode(ViewType type) {
    Navigator.of(context).pushAndRemoveUntil(
      NoPushAnimationMaterialPageRoute(
        builder: (context) => Home(
          tvMode: widget.tvMode,
          home: HomeManager(
            filters: Filters(
              viewType: type,
              mediaTypes: widget.home.filters.mediaTypes,
              sourceIds: widget.home.filters.sourceIds,
              sort: widget.home.filters.sort,
            ),
          ),
        ),
      ),
      (route) => false,
    );
  }

  void setNode(Node node) {
    final home = HomeManager(
      node: node,
      filters: Filters(
        viewType: ViewType.all,
        mediaTypes: widget.home.filters.mediaTypes,
        sourceIds: widget.home.filters.sourceIds,
        sort: widget.home.filters.sort,
      ),
    );
    if (widget.home.filters.groupId != null) {
      home.filters.groupId = widget.home.filters.groupId;
    } else if (node.type == NodeType.category) {
      home.filters.groupId = node.id;
    }
    if (node.type == NodeType.series) home.filters.seriesId = node.id;
    if (node.type == NodeType.season) {
      home.filters.seriesId = widget.home.filters.seriesId;
      home.filters.seasonId = node.id;
    }
    Navigator.of(context).push(
      NoPushAnimationMaterialPageRoute(
        builder: (context) => Home(home: home, tvMode: widget.tvMode),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: widget.home.node != null
          ? AppBar(
              title: Text(widget.home.node.toString()),
              automaticallyImplyLeading: !widget.tvMode,
              leading: !widget.tvMode
                  ? IconButton(
                      icon: const Icon(Icons.arrow_back),
                      onPressed: () => Navigator.of(context).pop(),
                    )
                  : null,
            )
          : null,
      body: Loading(
        child: SafeArea(
          child: LayoutBuilder(
            builder: (context, constraints) {
              final double width = constraints.maxWidth;
              final int crossAxisCount = (width / 350).floor().clamp(1, 3);
              return CustomScrollView(
                controller: _scrollController,
                slivers: [
                  if (widget.home.filters.viewType == ViewType.favorites &&
                      widget.home.node == null)
                    SliverToBoxAdapter(
                      child: Center(
                        child: SegmentedButton<bool>(
                          segments: const [
                            ButtonSegment(value: false, label: Text('Channels')),
                            ButtonSegment(value: true, label: Text('Groups')),
                          ],
                          selected: {_favoriteGroups},
                          onSelectionChanged: (selection) =>
                              selectFavoriteSection(selection.first),
                        ),
                      ),
                    ),
                  SliverToBoxAdapter(
                    child: Padding(
                      padding: const EdgeInsets.all(16),
                      child: Center(
                        child: TextField(
                          focusNode: _searchFocusNode,
                          style: TextStyle(
                            fontSize: Theme.of(
                              context,
                            ).textTheme.titleMedium?.fontSize!,
                          ),
                          controller: searchController,
                          textInputAction: TextInputAction.search,
                          onEditingComplete: _focusChannelsBelow,
                          onChanged: (query) {
                            _debounce?.cancel();
                            _debounce = Timer(
                              const Duration(milliseconds: 500),
                              () {
                                widget.home.filters.query = query;
                                load(false);
                              },
                            );
                          },
                          decoration: InputDecoration(
                            hintText: "Search...",
                            hintStyle: TextStyle(
                              fontSize: Theme.of(
                                context,
                              ).textTheme.titleMedium?.fontSize!,
                            ),
                            prefixIcon: const Icon(Icons.search),
                            border: OutlineInputBorder(
                              borderRadius: BorderRadius.circular(8),
                              borderSide: BorderSide.none,
                            ),
                            suffixIcon: Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                IconButton(
                                  focusNode: _keywordsFocusNode,
                                  onPressed: () {
                                    widget.home.filters.useKeywords =
                                        !widget.home.filters.useKeywords;
                                    load(false);
                                  },
                                  icon: Icon(
                                    widget.home.filters.useKeywords
                                        ? Icons.label
                                        : Icons.label_outline,
                                  ),
                                ),
                                IconButton(
                                  focusNode: _sortFocusNode,
                                  onPressed: showSortDialog,
                                  icon:
                                      widget.home.filters.sort == null ||
                                          widget.home.filters.sort ==
                                              SortType.provider
                                      ? const Icon(Icons.sort)
                                      : widget.home.filters.sort ==
                                            SortType.alphabeticalAsc
                                      ? const Icon(Icons.arrow_upward)
                                      : const Icon(Icons.arrow_downward),
                                ),
                              ],
                            ),
                            filled: true,
                          ),
                        ),
                      ),
                    ),
                  ),
                  SliverPadding(
                    padding: const EdgeInsets.fromLTRB(10, 5, 10, 10),
                    sliver: SliverGrid(
                      delegate: SliverChildBuilderDelegate((context, index) {
                        final channel = channels[index];
                        return ChannelTile(
                          key: ValueKey('${channel.mediaType}-${channel.id}'),
                          channel: channel,
                          parentContext: context,
                          setNode: setNode,
                          autofocus: index == currentlyFocusedChannel,
                          onSelect: () => currentlyFocusedChannel = index,
                          onFavoriteChanged: widget.home.filters.viewType == ViewType.favorites
                              ? () => load()
                              : null,
                        );
                      }, childCount: channels.length),
                      gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
                        crossAxisCount: crossAxisCount,
                        mainAxisExtent: 100,
                        mainAxisSpacing: 12,
                        crossAxisSpacing: 12,
                      ),
                    ),
                  ),
                ],
              );
            },
          ),
        ),
      ),
      bottomNavigationBar: !widget.tvMode
          ? BottomNav(
              startingView: getStartingView(),
              updateViewMode: updateViewMode,
              tvMode: widget.tvMode,
            )
          : null,
      floatingActionButton: !widget.tvMode
          ? IgnorePointer(
              ignoring: !scrolledDeepEnough,
              child: AnimatedOpacity(
                opacity: scrolledDeepEnough ? 1.0 : 0.0,
                duration: const Duration(milliseconds: 300),
                curve: Curves.easeInOut,
                child: FloatingActionButton(
                  onPressed: scrollToTop,
                  shape: const CircleBorder(),
                  tooltip: 'Scroll to Top',
                  child: const Icon(Icons.arrow_upward),
                ),
              ),
            )
          : null,
    );
  }
}
