function makeSpaceTree(selector, options) {
  var $chain = $(options.chain);
  var chain = String($chain.data("space-chain") || $chain.attr("value") || "")
    .split(",").map(function (id) { return id.trim(); }).filter(Boolean);
  var explicitAttr = $chain.attr("data-explicit-space");
  var explicitChain = String(explicitAttr || "").toLowerCase() === "true";
  var hasNonRootChain = chain.length > 1 || (chain.length === 1 && chain[0] !== "1");
  var forceChain = explicitChain || (explicitAttr === undefined && hasNonRootChain);
  return star.mountTree($(selector), starexecRoot + "services/space/subspaces", {
    rootId: -1,
    stateKey: options.stateKey,
    initial: chain.length ? undefined : "1",
    selectParentOnClose: true,
    select: options.select,
    ready: function (tree) {
      if (chain.length && (forceChain || !tree.get_selected().length)) {
        star.openTreePath(tree, chain, function (id) {
          if (forceChain || !tree.get_selected().length) {
            star.selectTreeNode(tree, id || "1");
          }
        });
      } else if (!tree.get_selected().length) {
        star.selectTreeNode(tree, "1");
      }
    },
  });
}
