import Foundation
import SwiftUI
#if os(iOS)
import UIKit
private typealias ReadingFont = UIFont
private typealias ReadingColor = UIColor
#elseif os(macOS)
import AppKit
private typealias ReadingFont = NSFont
private typealias ReadingColor = NSColor
#endif

/// Offsets belong to the displayed UTF-16 string. The caller maps them through NovelPresentation before saving.
struct NovelScrollStyle:Equatable {
  var size:CGFloat;var family:String;var bold:Bool;var justified:Bool
  var spacing:CGFloat;var leading:CGFloat;var gap:CGFloat;var indent:Bool
  var theme:String;var dark:Bool
  fileprivate func attributes(_ ink:CGColor)->[NSAttributedString.Key:Any] {
    let weight:ReadingFont.Weight=bold ? .bold:.regular
    let font:ReadingFont
    switch family {
    case "system":font = .systemFont(ofSize:size,weight:weight)
    case "monospace":font = .monospacedSystemFont(ofSize:size,weight:weight)
    default:font=ReadingFont(name:bold ? "TimesNewRomanPS-BoldMT":"TimesNewRomanPSMT",size:size) ?? .systemFont(ofSize:size,weight:weight)
    }
    let p=NSMutableParagraphStyle()
    p.alignment=justified ? .justified:.natural
    p.baseWritingDirection = .natural
    p.paragraphSpacing=gap;p.firstLineHeadIndent=indent ? size*2:0
    p.minimumLineHeight=size*leading
    #if os(iOS)
    let color=ReadingColor(cgColor:ink)
    #else
    let color=ReadingColor(cgColor:ink) ?? .textColor
    #endif
    return [.font:font,.foregroundColor:color,.paragraphStyle:p,.kern:spacing]
  }
}

struct NovelScrollingText {
  let text:NSString
  let anchor:Int32
  let style:NovelScrollStyle
  let paper:CGColor
  let ink:CGColor
  let moved:(Int32)->Void
  let toggle:()->Void
}

/// An acknowledgement of a user scroll is not a new programmatic seek.
struct NovelScrollAnchorGate {
  private(set) var requested:Int32?
  private var reported:[Int32]=[]
  mutating func report(_ value:Int32)->Bool {
    guard reported.last != value, !(reported.isEmpty && requested==value) else{return false}
    reported.append(value)
    if reported.count>24{reported.removeFirst(reported.count-24)}
    return true
  }
  mutating func shouldSeek(_ value:Int32,reflow:Bool)->Bool {
    if reflow {requested=value;reported=[];return true}
    guard requested != value else{return false}
    requested=value
    if let i=reported.lastIndex(of:value){reported.removeFirst(i+1);return false}
    reported=[];return true
  }
}

#if os(iOS)
extension NovelScrollingText:UIViewRepresentable {
  @MainActor final class Coordinator:NSObject,UITextViewDelegate,UIGestureRecognizerDelegate {
    var owner:NovelScrollingText
    var style:NovelScrollStyle?
    var identity:NSString?
    var gate=NovelScrollAnchorGate()
    var width:CGFloat=0
    var delivery:Task<Void,Never>?
    init(_ parent:NovelScrollingText){owner=parent}
    func userLocation(_ v:UITextView) {
      let lm=v.layoutManager, tc=v.textContainer
      guard lm.numberOfGlyphs>0 else{return}
      let point=CGPoint(x:tc.lineFragmentPadding+0.5,y:max(0,v.contentOffset.y+v.adjustedContentInset.top-v.textContainerInset.top+0.5))
      let glyph=lm.glyphIndex(for:point,in:tc)
      let line=lm.lineFragmentUsedRect(forGlyphAt:min(glyph,lm.numberOfGlyphs-1),effectiveRange:nil)
      let visible=lm.glyphRange(forBoundingRect:line,in:tc)
      let char=lm.characterRange(forGlyphRange:visible,actualGlyphRange:nil).location
      let safe=Int32(clamping:min(owner.text.length,max(0,char)))
      if gate.report(safe){owner.moved(safe)}
    }
    func scrollViewDidScroll(_ s:UIScrollView){
      guard (s.isDragging || s.isDecelerating),let v=s as? UITextView else{return}
      delivery?.cancel()
      delivery=Task{@MainActor [weak self,weak v] in
        try? await Task.sleep(nanoseconds:180_000_000)
        guard !Task.isCancelled,let v else{return};self?.userLocation(v)
      }
    }
    func scrollViewDidEndDragging(_ s:UIScrollView,willDecelerate d:Bool){if !d,let v=s as? UITextView{delivery?.cancel();userLocation(v)}}
    func scrollViewDidEndDecelerating(_ s:UIScrollView){if let v=s as? UITextView{userLocation(v)}}
    func scrollViewDidScrollToTop(_ s:UIScrollView){if let v=s as? UITextView{userLocation(v)}}
    func gestureRecognizer(_ gestureRecognizer:UIGestureRecognizer,shouldRecognizeSimultaneouslyWith otherGestureRecognizer:UIGestureRecognizer)->Bool{true}
    @objc func tapped(){owner.toggle()}
    func update(_ v:UITextView,_ next:NovelScrollingText){
      owner=next
      let changed=identity !== next.text || style != next.style
      if changed {
        identity=next.text;style=next.style
        v.attributedText=NSAttributedString(string:next.text as String,attributes:next.style.attributes(next.ink))
        v.backgroundColor=UIColor(cgColor:next.paper)
      }
      guard v.bounds.width>1 else{return}
      let resized=width != v.bounds.width;width=v.bounds.width
      guard gate.shouldSeek(next.anchor,reflow:changed || resized) else{return}
      guard next.text.length>0 else{return}
      let char=min(next.text.length-1,max(0,Int(next.anchor)))
      let m=v.layoutManager,rg=m.glyphRange(forCharacterRange:NSRange(location:char,length:1),actualCharacterRange:nil)
      m.ensureLayout(forGlyphRange:rg)
      let rect=m.lineFragmentRect(forGlyphAt:rg.location,effectiveRange:nil)
      let hi=max(-v.adjustedContentInset.top,v.contentSize.height-v.bounds.height+v.adjustedContentInset.bottom)
      let y=min(hi,max(-v.adjustedContentInset.top,rect.minY+v.textContainerInset.top-v.adjustedContentInset.top))
      v.setContentOffset(CGPoint(x:0,y:y),animated:false)
    }
  }
  func makeCoordinator()->Coordinator{Coordinator(self)}
  func makeUIView(context:Context)->UITextView {
    let v=UITextView();v.isEditable=false;v.isSelectable=false;v.isScrollEnabled=true;v.delegate=context.coordinator;v.textContainerInset = .zero
    v.textContainer.lineFragmentPadding=0
    let tap=UITapGestureRecognizer(target:context.coordinator,action:#selector(Coordinator.tapped));tap.cancelsTouchesInView=false;tap.delegate=context.coordinator;v.addGestureRecognizer(tap)
    v.accessibilityIdentifier="novel-native-scroll";return v
  }
  func updateUIView(_ v:UITextView,context:Context){context.coordinator.update(v,self)}
  static func dismantleUIView(_ v:UITextView,coordinator:Coordinator){coordinator.delivery?.cancel();v.delegate=nil}
}
#elseif os(macOS)
extension NovelScrollingText:NSViewRepresentable {
  @MainActor final class Coordinator:NSObject {
    var owner:NovelScrollingText;var style:NovelScrollStyle?;var identity:NSString?
    var gate=NovelScrollAnchorGate();var width:CGFloat=0
    init(_ owner:NovelScrollingText){self.owner=owner}
    @objc func stopped(_ n:Notification){
      guard let scroll=n.object as? NSScrollView,let v=scroll.documentView as? NSTextView,let lm=v.layoutManager,let tc=v.textContainer,lm.numberOfGlyphs>0 else{return}
      let p=CGPoint(x:1,y:max(0,scroll.contentView.bounds.minY-v.textContainerOrigin.y+0.5))
      let g=min(lm.numberOfGlyphs-1,lm.glyphIndex(for:p,in:tc))
      var r=NSRange();_=lm.lineFragmentUsedRect(forGlyphAt:g,effectiveRange:&r)
      let index=Int32(clamping:lm.characterRange(forGlyphRange:r,actualGlyphRange:nil).location)
      if gate.report(index){owner.moved(index)}
    }
    func update(_ s:NSScrollView,_ next:NovelScrollingText){
      owner=next
      guard let v=s.documentView as? NSTextView,let lm=v.layoutManager else{return}
      let changed=identity !== next.text || style != next.style
      if changed {
        identity=next.text;style=next.style
        v.textStorage?.setAttributedString(NSAttributedString(string:next.text as String,attributes:next.style.attributes(next.ink)))
        v.backgroundColor=NSColor(cgColor:next.paper) ?? .textBackgroundColor
      }
      let w=s.contentSize.width;guard w>1 else{return};let resized=width != w;width=w
      guard gate.shouldSeek(next.anchor,reflow:changed || resized),next.text.length>0 else{return}
      let rg=lm.glyphRange(forCharacterRange:NSRange(location:min(next.text.length-1,max(0,Int(next.anchor))),length:1),actualCharacterRange:nil)
      lm.ensureLayout(forGlyphRange:rg)
      let rect=lm.lineFragmentRect(forGlyphAt:rg.location,effectiveRange:nil)
      s.contentView.scroll(to:CGPoint(x:0,y:max(0,rect.minY+v.textContainerOrigin.y)))
      s.reflectScrolledClipView(s.contentView)
    }
  }
  func makeCoordinator()->Coordinator{Coordinator(self)}
  func makeNSView(context:Context)->NSScrollView{
    let s=NSTextView.scrollableTextView();guard let v=s.documentView as? NSTextView else{return s}
    v.isEditable=false;v.isSelectable=true;v.textContainerInset = .zero;v.textContainer?.lineFragmentPadding=0
    s.setAccessibilityIdentifier("novel-native-scroll")
    NotificationCenter.default.addObserver(context.coordinator,selector:#selector(Coordinator.stopped(_:)),name:NSScrollView.didEndLiveScrollNotification,object:s)
    return s
  }
  func updateNSView(_ s:NSScrollView,context:Context){context.coordinator.update(s,self)}
  static func dismantleNSView(_ nsView:NSScrollView,coordinator:Coordinator){NotificationCenter.default.removeObserver(coordinator)}
}
#endif
